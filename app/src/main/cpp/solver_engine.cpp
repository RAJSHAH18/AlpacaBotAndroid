#include "solver_engine.hpp"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <sstream>
#include <string>
#include <thread>
#include <unordered_set>
#include <vector>

namespace alpaca {
namespace {

inline int popcount64(uint64_t x) {
#if defined(__GNUC__) || defined(__clang__)
    return __builtin_popcountll(x);
#else
    x = x - ((x >> 1) & 0x5555555555555555ULL);
    x = (x & 0x3333333333333333ULL) + ((x >> 2) & 0x3333333333333333ULL);
    return static_cast<int>((((x + (x >> 4)) & 0x0F0F0F0F0F0F0F0FULL) * 0x0101010101010101ULL) >> 56);
#endif
}

inline int ctz64(uint64_t x) {
#if defined(__GNUC__) || defined(__clang__)
    return __builtin_ctzll(x);
#else
    static constexpr int DeBruijn64[64] = {
         0,  1, 48,  2, 57, 49, 28,  3,
        61, 58, 50, 42, 38, 29, 17,  4,
        62, 55, 59, 36, 53, 51, 43, 22,
        45, 39, 33, 30, 24, 18, 12,  5,
        63, 47, 56, 27, 60, 41, 37, 16,
        54, 35, 52, 21, 44, 32, 23, 11,
        46, 26, 40, 15, 34, 20, 31, 10,
        25, 14, 19,  9, 13,  8,  7,  6
    };
    uint64_t lsb = x & (~x + 1ULL);
    return DeBruijn64[(lsb * 0x03F79D71B4CB0A89ULL) >> 58];
#endif
}

struct Bits5 {
    uint64_t w0 = 0, w1 = 0, w2 = 0, w3 = 0, w4 = 0;

    inline void set(int i) {
        int blk = i >> 6;
        uint64_t m = 1ULL << (i & 63);
        if (blk == 0) w0 |= m;
        else if (blk == 1) w1 |= m;
        else if (blk == 2) w2 |= m;
        else if (blk == 3) w3 |= m;
        else w4 |= m;
    }

    inline void clr(int i) {
        int blk = i >> 6;
        uint64_t m = ~(1ULL << (i & 63));
        if (blk == 0) w0 &= m;
        else if (blk == 1) w1 &= m;
        else if (blk == 2) w2 &= m;
        else if (blk == 3) w3 &= m;
        else w4 &= m;
    }

    inline bool get(int i) const {
        int blk = i >> 6;
        int sh = i & 63;
        if (blk == 0) return ((w0 >> sh) & 1ULL) != 0;
        if (blk == 1) return ((w1 >> sh) & 1ULL) != 0;
        if (blk == 2) return ((w2 >> sh) & 1ULL) != 0;
        if (blk == 3) return ((w3 >> sh) & 1ULL) != 0;
        return ((w4 >> sh) & 1ULL) != 0;
    }

    inline bool is_empty() const {
        return (w0 | w1 | w2 | w3 | w4) == 0ULL;
    }

    inline int popcount() const {
        return popcount64(w0) + popcount64(w1) + popcount64(w2) + popcount64(w3) + popcount64(w4);
    }
};

struct MoveNode {
    int32_t parent = 0;
    uint8_t cmd = 0;   // 150=touch, 16=own WH push, 153=own WH pull, 21=hot time
    int16_t val = -1;  // block index (150/16/153) or block type (21)
};

struct SearchState {
    int64_t score = 0;
    int32_t ev = 0;
    int32_t parent_node_id = 0;
    int16_t vis_cnt = 0;
    int16_t wh_idx = -1;   // -1 = empty warehouse, else block index 0..N-1
    uint8_t banked = 0;    // 0..3 matches banked toward own WH push (16)
    uint8_t diam = 0;      // 0..5 diamond triplets toward Hot Time (21)
    uint8_t cmd1 = 0;
    uint8_t cmd2 = 0;
    int16_t val1 = -1;
    int16_t val2 = -1;
    int16_t ht_type = 0;
    Bits5 rem{};
    Bits5 vis{};
    uint64_t tray_ids = 0; // bits 0..3 = len (0..6); slot i = 9-bit block idx at (4 + i*9)
};

struct Profile {
    int beam_w;
    int hw;
    int dww;
    int leaf_pen;
    int tray_pen;
    int vis_bon;
    int match_w;
    int layer_w;
    int diam_w;
    uint32_t jitter_mask;
    uint32_t seed;
    bool use_own_wh;
    const char* name;
};

struct CandInput {
    int cand_id = 0;
    int start_k = 0;
    Bits5 start_rem{};
    Bits5 start_vis{};
    uint64_t start_tray_ids = 0;
    int16_t start_wh_idx = -1;
    uint8_t start_banked = 0;
    uint8_t start_diam = 0;
};

struct WorkerResult {
    int cand_id = 0;
    int cleared = 0;
    int eff_tray_len = 99;
    int avg_beam = 0;
    std::string profile_name;
    std::vector<MoveNode> path;
};

struct BoardCtx {
    int mode = 0;
    int N = 0;
    int allow_ht = 0;
    int allow_wh = 0;
    int timeout_ms = 12000;
    int beam_mult_pct = 100;
    int wave_count = 3;
    int max_threads = 4;
    int max_type = 1;
    int tile_h = 16;
    int tile_w = 20;

    std::vector<int> b_layers;
    std::vector<int> b_rows;
    std::vector<int> b_cols;
    std::vector<int> b_types;
    std::vector<Bits5> covers;
    std::vector<Bits5> covered_by;
    std::vector<Bits5> type_mask;
    std::vector<int> depth_w;
    std::vector<int> tower_h;
    Bits5 init_vis{};
    int init_vis_cnt = 0;

    std::chrono::steady_clock::time_point t0;
    std::atomic<int> global_solved{0};
    int global_stop_target = 1;

    inline int64_t elapsed_ms() const {
        auto now = std::chrono::steady_clock::now();
        return std::chrono::duration_cast<std::chrono::milliseconds>(now - t0).count();
    }

    static inline int tr_len(uint64_t tr) { return static_cast<int>(tr & 0xFULL); }
    static inline int tr_get(uint64_t tr, int i) { return static_cast<int>((tr >> (4 + i * 9)) & 511ULL); }

    inline uint64_t tr_type_sig(uint64_t tr) const {
        int len = tr_len(tr);
        uint64_t sig = static_cast<uint64_t>(len);
        for (int i = 0; i < len; ++i) {
            int id = tr_get(tr, i);
            sig |= (static_cast<uint64_t>(b_types[id]) << (4 + i * 5));
        }
        return sig;
    }

    inline uint64_t pack_tray_ids_sorted(const std::vector<int>& ids) const {
        std::vector<int> arr = ids;
        std::sort(arr.begin(), arr.end(), [&](int a, int b) {
            if (b_types[a] != b_types[b]) return b_types[a] < b_types[b];
            return a < b;
        });
        uint64_t tr = static_cast<uint64_t>(arr.size());
        for (size_t i = 0; i < arr.size(); ++i) {
            tr |= (static_cast<uint64_t>(arr[i]) << (4 + static_cast<int>(i) * 9));
        }
        return tr;
    }

    inline bool tr_add_or_match(uint64_t tr, int b_idx, uint64_t& out_tr, bool& matched) const {
        int len = tr_len(tr);
        int t = b_types[b_idx];
        int c = 0;
        for (int i = 0; i < len; ++i) {
            if (b_types[tr_get(tr, i)] == t) ++c;
        }
        if (c == 2) {
            uint64_t nt = 0ULL;
            int k = 0;
            for (int i = 0; i < len; ++i) {
                int id = tr_get(tr, i);
                if (b_types[id] != t) {
                    nt |= (static_cast<uint64_t>(id) << (4 + k * 9));
                    ++k;
                }
            }
            out_tr = nt | static_cast<uint64_t>(k);
            matched = true;
            return true;
        }
        matched = false;
        if (len >= 6) {
            out_tr = 0ULL;
            return false;
        }
        uint64_t ins = 0ULL;
        int p = 0;
        bool done = false;
        for (int i = 0; i < len; ++i) {
            int id = tr_get(tr, i);
            int vt = b_types[id];
            if (!done && (t < vt || (t == vt && b_idx < id))) {
                ins |= (static_cast<uint64_t>(b_idx) << (4 + p * 9));
                ++p;
                done = true;
            }
            ins |= (static_cast<uint64_t>(id) << (4 + p * 9));
            ++p;
        }
        if (!done) {
            ins |= (static_cast<uint64_t>(b_idx) << (4 + p * 9));
            ++p;
        }
        out_tr = ins | static_cast<uint64_t>(p);
        return true;
    }

    static inline uint64_t tr_remove_id(uint64_t tr, int rem_id) {
        int len = tr_len(tr);
        uint64_t nt = 0ULL;
        int k = 0;
        for (int i = 0; i < len; ++i) {
            int id = tr_get(tr, i);
            if (id != rem_id) {
                nt |= (static_cast<uint64_t>(id) << (4 + k * 9));
                ++k;
            }
        }
        return nt | static_cast<uint64_t>(k);
    }

    inline uint64_t tr_remove_type(uint64_t tr, int t) const {
        int len = tr_len(tr);
        uint64_t nt = 0ULL;
        int k = 0;
        for (int i = 0; i < len; ++i) {
            int id = tr_get(tr, i);
            if (b_types[id] != t) {
                nt |= (static_cast<uint64_t>(id) << (4 + k * 9));
                ++k;
            }
        }
        return nt | static_cast<uint64_t>(k);
    }

    inline bool is_uncovered(int idx, const Bits5& rem) const {
        const Bits5& c = covers[idx];
        return ((c.w0 & ~rem.w0) | (c.w1 & ~rem.w1) | (c.w2 & ~rem.w2)
              | (c.w3 & ~rem.w3) | (c.w4 & ~rem.w4)) == 0ULL;
    }

    inline int vis_type_cnt(const Bits5& vis, int t) const {
        const Bits5& tm = type_mask[t];
        int c = 0;
        uint64_t x0 = vis.w0 & tm.w0; if (x0) c += popcount64(x0);
        uint64_t x1 = vis.w1 & tm.w1; if (x1) c += popcount64(x1);
        uint64_t x2 = vis.w2 & tm.w2; if (x2) c += popcount64(x2);
        uint64_t x3 = vis.w3 & tm.w3; if (x3) c += popcount64(x3);
        uint64_t x4 = vis.w4 & tm.w4; if (x4) c += popcount64(x4);
        return c;
    }

    inline uint64_t hash_state(const Bits5& rem, uint64_t tray_ids, int16_t wh_idx, uint8_t banked, uint8_t diam) const {
        uint64_t wh_code = (wh_idx >= 0) ? static_cast<uint64_t>(b_types[wh_idx] + 8) : static_cast<uint64_t>(banked);
        uint64_t key2 = tr_type_sig(tray_ids) ^ (wh_code << 36) ^ (static_cast<uint64_t>(diam) << 44);
        return (rem.w0 * 0x9E3779B97F4A7C15ULL)
             ^ (rem.w1 * 0xBF58476D1CE4E5B9ULL)
             ^ (rem.w2 * 0x94D049BB133111EBULL)
             ^ (rem.w3 * 0x517CC1B727220A95ULL)
             ^ (rem.w4 * 0x6C62272E07BB0142ULL)
             ^ (key2 * 0x2545F4914F6CDD1DULL);
    }

    inline int apply_move(int mi, Bits5& rem, Bits5& vis) const {
        rem.set(mi);
        vis.clr(mi);
        int added = 0;
        const Bits5& cb = covered_by[mi];
        uint64_t u0 = cb.w0 & ~rem.w0 & ~vis.w0;
        while (u0) { int b = ctz64(u0); u0 &= u0 - 1ULL; if (is_uncovered(b, rem)) { vis.set(b); ++added; } }
        uint64_t u1 = cb.w1 & ~rem.w1 & ~vis.w1;
        while (u1) { int b = ctz64(u1); u1 &= u1 - 1ULL; int idx = 64 + b; if (is_uncovered(idx, rem)) { vis.set(idx); ++added; } }
        uint64_t u2 = cb.w2 & ~rem.w2 & ~vis.w2;
        while (u2) { int b = ctz64(u2); u2 &= u2 - 1ULL; int idx = 128 + b; if (is_uncovered(idx, rem)) { vis.set(idx); ++added; } }
        uint64_t u3 = cb.w3 & ~rem.w3 & ~vis.w3;
        while (u3) { int b = ctz64(u3); u3 &= u3 - 1ULL; int idx = 192 + b; if (is_uncovered(idx, rem)) { vis.set(idx); ++added; } }
        uint64_t u4 = cb.w4 & ~rem.w4 & ~vis.w4;
        while (u4) { int b = ctz64(u4); u4 &= u4 - 1ULL; int idx = 256 + b; if (is_uncovered(idx, rem)) { vis.set(idx); ++added; } }
        return added - 1;
    }

    int apply_hot_time(int elim_type, Bits5& rem, Bits5& vis, const int* exc_w, int& elim_ev) const {
        const Bits5& tm = type_mask[elim_type];
        Bits5 elim;
        elim.w0 = tm.w0 & ~rem.w0;
        elim.w1 = tm.w1 & ~rem.w1;
        elim.w2 = tm.w2 & ~rem.w2;
        elim.w3 = tm.w3 & ~rem.w3;
        elim.w4 = tm.w4 & ~rem.w4;

        int elim_cnt = elim.popcount();
        elim_ev = 0;
        rem.w0 |= elim.w0; rem.w1 |= elim.w1; rem.w2 |= elim.w2; rem.w3 |= elim.w3; rem.w4 |= elim.w4;
        vis.w0 &= ~elim.w0; vis.w1 &= ~elim.w1; vis.w2 &= ~elim.w2; vis.w3 &= ~elim.w3; vis.w4 &= ~elim.w4;

        Bits5 aff{};
        uint64_t e0 = elim.w0;
        while (e0) { int b = ctz64(e0); e0 &= e0 - 1ULL; if (exc_w) elim_ev += exc_w[b]; const Bits5& cb = covered_by[b]; aff.w0 |= cb.w0; aff.w1 |= cb.w1; aff.w2 |= cb.w2; aff.w3 |= cb.w3; aff.w4 |= cb.w4; }
        uint64_t e1 = elim.w1;
        while (e1) { int b = ctz64(e1); e1 &= e1 - 1ULL; int ix = 64 + b; if (exc_w) elim_ev += exc_w[ix]; const Bits5& cb = covered_by[ix]; aff.w0 |= cb.w0; aff.w1 |= cb.w1; aff.w2 |= cb.w2; aff.w3 |= cb.w3; aff.w4 |= cb.w4; }
        uint64_t e2 = elim.w2;
        while (e2) { int b = ctz64(e2); e2 &= e2 - 1ULL; int ix = 128 + b; if (exc_w) elim_ev += exc_w[ix]; const Bits5& cb = covered_by[ix]; aff.w0 |= cb.w0; aff.w1 |= cb.w1; aff.w2 |= cb.w2; aff.w3 |= cb.w3; aff.w4 |= cb.w4; }
        uint64_t e3 = elim.w3;
        while (e3) { int b = ctz64(e3); e3 &= e3 - 1ULL; int ix = 192 + b; if (exc_w) elim_ev += exc_w[ix]; const Bits5& cb = covered_by[ix]; aff.w0 |= cb.w0; aff.w1 |= cb.w1; aff.w2 |= cb.w2; aff.w3 |= cb.w3; aff.w4 |= cb.w4; }
        uint64_t e4 = elim.w4;
        while (e4) { int b = ctz64(e4); e4 &= e4 - 1ULL; int ix = 256 + b; if (exc_w) elim_ev += exc_w[ix]; const Bits5& cb = covered_by[ix]; aff.w0 |= cb.w0; aff.w1 |= cb.w1; aff.w2 |= cb.w2; aff.w3 |= cb.w3; aff.w4 |= cb.w4; }

        uint64_t a0 = aff.w0 & ~rem.w0 & ~vis.w0;
        while (a0) { int b = ctz64(a0); a0 &= a0 - 1ULL; if (is_uncovered(b, rem)) vis.set(b); }
        uint64_t a1 = aff.w1 & ~rem.w1 & ~vis.w1;
        while (a1) { int b = ctz64(a1); a1 &= a1 - 1ULL; int idx = 64 + b; if (is_uncovered(idx, rem)) vis.set(idx); }
        uint64_t a2 = aff.w2 & ~rem.w2 & ~vis.w2;
        while (a2) { int b = ctz64(a2); a2 &= a2 - 1ULL; int idx = 128 + b; if (is_uncovered(idx, rem)) vis.set(idx); }
        uint64_t a3 = aff.w3 & ~rem.w3 & ~vis.w3;
        while (a3) { int b = ctz64(a3); a3 &= a3 - 1ULL; int idx = 192 + b; if (is_uncovered(idx, rem)) vis.set(idx); }
        uint64_t a4 = aff.w4 & ~rem.w4 & ~vis.w4;
        while (a4) { int b = ctz64(a4); a4 &= a4 - 1ULL; int idx = 256 + b; if (is_uncovered(idx, rem)) vis.set(idx); }
        return elim_cnt;
    }

    int pick_wh_push(uint64_t tr_ids, const Bits5& vis, int out_ids[2]) const {
        int len = tr_len(tr_ids);
        int best_deep = -1, best_deep_key = -1000000000;
        int best_quick = -1, best_quick_key = -1000000000;
        for (int i = 0; i < len; ) {
            int id = tr_get(tr_ids, i);
            int t = b_types[id];
            int c = 1;
            while (i + c < len && b_types[tr_get(tr_ids, i + c)] == t) ++c;
            i += c;
            if (c == 1) {
                int vc = vis_type_cnt(vis, t);
                if (vc >= 2) continue;
                int d_key = (vc == 0 ? 50000 : 10000) + depth_w[id];
                if (d_key > best_deep_key) { best_deep_key = d_key; best_deep = id; }
                int q_key = (vc == 1 ? 50000 : 10000) + depth_w[id];
                if (q_key > best_quick_key) { best_quick_key = q_key; best_quick = id; }
            }
        }
        if (best_deep == -1 && len > 0) best_deep = tr_get(tr_ids, 0);
        int cnt = 0;
        if (best_deep != -1) out_ids[cnt++] = best_deep;
        if (best_quick != -1 && best_quick != best_deep) out_ids[cnt++] = best_quick;
        return cnt;
    }

    inline void collect_eg_cand(int mi, uint64_t tr_ids, int L, int wh_t, uint32_t& seen_leaf,
                                int* eg_cands, int* eg_pris, int base_off, int& cn) const {
        int mt = b_types[mi];
        if (depth_w[mi] == 0) {
            uint32_t bit_t = 1U << mt;
            if (seen_leaf & bit_t) return;
            seen_leaf |= bit_t;
        }
        int c = 0;
        for (int j = 0; j < L; ++j) {
            if (b_types[tr_get(tr_ids, j)] == mt) ++c;
        }
        if (L >= 6 && c < 2) return;
        int eff_c = c + ((mt == wh_t && L < 6) ? 1 : 0);
        eg_cands[base_off + cn] = mi;
        eg_pris[base_off + cn] = (eff_c >= 2 ? 100000 : (c == 1 ? 50000 : 10000)) + depth_w[mi] * 100 + tower_h[mi] * 300;
        ++cn;
    }

    bool endgame_dfs(int k, int depth, Bits5 rem, Bits5 vis, uint64_t tr_ids, int16_t wh_idx,
                     uint8_t banked, uint8_t diam, bool use_wh, int& budget, int& end_tray_len,
                     std::unordered_set<uint64_t>& seen, std::vector<MoveNode>& suffix,
                     int* eg_cands, int* eg_pris, int64_t deadline_ms) const {
        if (k == N) {
            int fin_l = tr_len(tr_ids);
            if (fin_l <= 5 && wh_idx < 0) { end_tray_len = fin_l; return true; }
            return false;
        }
        if (budget <= 0 || depth >= 56) return false;
        if (global_solved.load(std::memory_order_relaxed) >= global_stop_target) return false;
        if ((budget & 127) == 0 && elapsed_ms() >= deadline_ms) return false;
        --budget;

        uint64_t h = hash_state(rem, tr_ids, wh_idx, banked, diam);
        if (!seen.insert(h).second) return false;

        int L = tr_len(tr_ids);
        int wh_t = (wh_idx >= 0) ? b_types[wh_idx] : -1;
        int base_off = depth * 64;
        int cn = 0;
        uint32_t seen_leaf = 0U;

        uint64_t v0 = vis.w0; while (v0 && cn < 64) { int b = ctz64(v0); v0 &= v0 - 1ULL; collect_eg_cand(b, tr_ids, L, wh_t, seen_leaf, eg_cands, eg_pris, base_off, cn); }
        uint64_t v1 = vis.w1; while (v1 && cn < 64) { int b = ctz64(v1); v1 &= v1 - 1ULL; collect_eg_cand(64 + b, tr_ids, L, wh_t, seen_leaf, eg_cands, eg_pris, base_off, cn); }
        uint64_t v2 = vis.w2; while (v2 && cn < 64) { int b = ctz64(v2); v2 &= v2 - 1ULL; collect_eg_cand(128 + b, tr_ids, L, wh_t, seen_leaf, eg_cands, eg_pris, base_off, cn); }
        uint64_t v3 = vis.w3; while (v3 && cn < 64) { int b = ctz64(v3); v3 &= v3 - 1ULL; collect_eg_cand(192 + b, tr_ids, L, wh_t, seen_leaf, eg_cands, eg_pris, base_off, cn); }
        uint64_t v4 = vis.w4; while (v4 && cn < 64) { int b = ctz64(v4); v4 &= v4 - 1ULL; collect_eg_cand(256 + b, tr_ids, L, wh_t, seen_leaf, eg_cands, eg_pris, base_off, cn); }

        if (cn == 0) {
            if (use_wh && wh_idx < 0 && banked >= 3 && L >= 5 && k < N - 2) {
                int push_ids[2];
                int pc = pick_wh_push(tr_ids, vis, push_ids);
                for (int pi = 0; pi < pc; ++pi) {
                    int pid = push_ids[pi];
                    uint64_t p_tr = tr_remove_id(tr_ids, pid);
                    suffix.push_back(MoveNode{0, 16, static_cast<int16_t>(pid)});
                    if (endgame_dfs(k, depth + 1, rem, vis, p_tr, static_cast<int16_t>(pid), 0, diam, use_wh,
                                    budget, end_tray_len, seen, suffix, eg_cands, eg_pris, deadline_ms))
                        return true;
                    suffix.pop_back();
                }
            }
            return false;
        }

        for (int i = 1; i < cn; ++i) {
            int cp = eg_pris[base_off + i];
            int cm = eg_cands[base_off + i];
            int j = i - 1;
            while (j >= 0 && eg_pris[base_off + j] < cp) {
                eg_pris[base_off + j + 1] = eg_pris[base_off + j];
                eg_cands[base_off + j + 1] = eg_cands[base_off + j];
                --j;
            }
            eg_pris[base_off + j + 1] = cp;
            eg_cands[base_off + j + 1] = cm;
        }

        for (int i = 0; i < cn; ++i) {
            int mi = eg_cands[base_off + i];
            int mt = b_types[mi];
            uint64_t nt = 0;
            bool matched = false;
            if (!tr_add_or_match(tr_ids, mi, nt, matched)) continue;

            Bits5 nr = rem;
            Bits5 nv = vis;
            apply_move(mi, nr, nv);
            uint8_t nd = diam;
            int16_t n_wh = wh_idx;
            uint8_t n_bk = banked;

            if (matched) {
                if (mt == 1) nd = static_cast<uint8_t>(nd + 1);
                if (n_wh < 0 && n_bk < 3) n_bk = static_cast<uint8_t>(n_bk + 1);
            }

            size_t base_len = suffix.size();
            suffix.push_back(MoveNode{0, 150, static_cast<int16_t>(mi)});

            if (n_wh >= 0) {
                int cur_wh_t = b_types[n_wh];
                int cnt_w = 0;
                int nL = tr_len(nt);
                for (int ti = 0; ti < nL; ++ti) if (b_types[tr_get(nt, ti)] == cur_wh_t) ++cnt_w;
                if (cnt_w >= 2) {
                    nt = tr_remove_type(nt, cur_wh_t);
                    suffix.push_back(MoveNode{0, 153, n_wh});
                    if (cur_wh_t == 1) nd = static_cast<uint8_t>(nd + 1);
                    n_wh = -1;
                    n_bk = 0;
                }
            }

            if (allow_ht != 0 && nd >= 5 && !nv.is_empty()) {
                int avoid_t = (n_wh >= 0) ? b_types[n_wh] : -1;
                bool has_non1 = false;
                for (int ht = 2; ht <= max_type; ++ht) {
                    if (ht != avoid_t && vis_type_cnt(nv, ht) > 0) { has_non1 = true; break; }
                }
                for (int ht = 1; ht <= max_type; ++ht) {
                    if (has_non1 && (ht == 1 || ht == avoid_t)) continue;
                    if (vis_type_cnt(nv, ht) == 0) continue;
                    Bits5 hr = nr;
                    Bits5 hv = nv;
                    int dummy_ev = 0;
                    int elim_cnt = apply_hot_time(ht, hr, hv, nullptr, dummy_ev);
                    suffix.push_back(MoveNode{0, 21, static_cast<int16_t>(ht)});
                    if (endgame_dfs(k + 1 + elim_cnt, depth + 1, hr, hv, 0ULL, n_wh, n_bk, 0, use_wh,
                                    budget, end_tray_len, seen, suffix, eg_cands, eg_pris, deadline_ms))
                        return true;
                    suffix.pop_back();
                }
            } else {
                if (endgame_dfs(k + 1, depth + 1, nr, nv, nt, n_wh, n_bk, nd, use_wh,
                                budget, end_tray_len, seen, suffix, eg_cands, eg_pris, deadline_ms))
                    return true;
            }

            suffix.resize(base_len);
        }

        if (use_wh && wh_idx < 0 && banked >= 3 && L >= 5 && k < N - 2) {
            int push_ids[2];
            int pc = pick_wh_push(tr_ids, vis, push_ids);
            for (int pi = 0; pi < pc; ++pi) {
                int pid = push_ids[pi];
                uint64_t p_tr = tr_remove_id(tr_ids, pid);
                suffix.push_back(MoveNode{0, 16, static_cast<int16_t>(pid)});
                if (endgame_dfs(k, depth + 1, rem, vis, p_tr, static_cast<int16_t>(pid), 0, diam, use_wh,
                                budget, end_tray_len, seen, suffix, eg_cands, eg_pris, deadline_ms))
                    return true;
                suffix.pop_back();
            }
        }
        return false;
    }

    static void partition_top_k(SearchState* arr, int count, int k) {
        int lo = 0, hi = count - 1;
        uint32_t rng = 0x12345678U;
        while (lo < hi) {
            rng ^= rng << 13;
            rng ^= rng >> 17;
            rng ^= rng << 5;
            int piv_idx = lo + static_cast<int>(rng % static_cast<uint32_t>(hi - lo + 1));
            int64_t piv = arr[piv_idx].score;
            int lt = lo, i = lo, gt = hi;
            while (i <= gt) {
                int64_t s = arr[i].score;
                if (s > piv) { std::swap(arr[lt], arr[i]); ++lt; ++i; }
                else if (s < piv) { std::swap(arr[i], arr[gt]); --gt; }
                else { ++i; }
            }
            if (k < lt) hi = lt - 1;
            else if (k > gt) lo = gt + 1;
            else break;
        }
    }

    std::vector<MoveNode> build_path(const std::vector<MoveNode>& arena, const SearchState& final_st,
                                     const std::vector<MoveNode>* eg_suffix) const {
        std::vector<MoveNode> path;
        path.reserve(N + 24);
        if (!eg_suffix) {
            if (final_st.ht_type > 0) path.push_back(MoveNode{0, 21, final_st.ht_type});
            if (final_st.cmd2 != 0) path.push_back(MoveNode{0, final_st.cmd2, final_st.val2});
            if (final_st.cmd1 != 0) path.push_back(MoveNode{0, final_st.cmd1, final_st.val1});
        }
        int p = final_st.parent_node_id;
        while (p > 0) {
            path.push_back(arena[p]);
            p = arena[p].parent;
        }
        std::reverse(path.begin(), path.end());
        if (eg_suffix) {
            path.insert(path.end(), eg_suffix->begin(), eg_suffix->end());
        }
        return path;
    }

    inline void insert_if_alive(SearchState& ns, const Profile& P, bool use_wh, int cur_gen,
                                int ht_mask, int max_nxt, std::vector<SearchState>& nxt_buf,
                                std::vector<uint64_t>& ht_key, std::vector<int>& ht_val,
                                std::vector<int>& ht_gen, int& nxt_cnt) const {
        int nL = tr_len(ns.tray_ids);
        int wh_t = (ns.wh_idx >= 0) ? b_types[ns.wh_idx] : -1;
        int mb = 0;
        bool has_live_pair6 = false;
        int t_wh_cnt = 0;

        for (int ti = 0; ti < nL; ) {
            int xt = b_types[tr_get(ns.tray_ids, ti)];
            int xc = 1;
            while (ti + xc < nL && b_types[tr_get(ns.tray_ids, ti + xc)] == xt) ++xc;
            ti += xc;
            if (xt == wh_t) t_wh_cnt = xc;
            int vtc = vis_type_cnt(ns.vis, xt);
            if (xc == 2) {
                if (vtc >= 1) { mb += P.match_w * 2; has_live_pair6 = true; }
                else mb -= (P.match_w / 3);
            } else {
                int eff_c = xc + (xt == wh_t ? 1 : 0);
                if (eff_c >= 2 && vtc >= 1) mb += P.match_w * 2;
                else mb += (vtc >= 2 ? P.match_w : (vtc == 1 ? P.match_w / 4 : 0));
            }
        }
        if (nL == 6 && !has_live_pair6) return;

        int64_t wh_bon = 0;
        if (use_wh) {
            if (ns.wh_idx < 0) wh_bon = (ns.banked >= 3) ? 26000LL : (static_cast<int64_t>(ns.banked) * 4000LL);
            else {
                int v_wh = vis_type_cnt(ns.vis, wh_t);
                wh_bon = (t_wh_cnt + v_wh >= 2) ? 14000LL : -4500LL;
            }
        }

        // Penalize clogged trays holding multiple blocked singleton types (vtc==0) so beam prioritizes matchable states
        int blocked_singles = 0;
        for (int ti = 0; ti < nL; ) {
            int xt = b_types[tr_get(ns.tray_ids, ti)];
            int xc = 1;
            while (ti + xc < nL && b_types[tr_get(ns.tray_ids, ti + xc)] == xt) ++xc;
            ti += xc;
            if (xc == 1 && xt != wh_t && vis_type_cnt(ns.vis, xt) == 0) ++blocked_singles;
        }
        int64_t clog_pen = (blocked_singles >= 3) ? (static_cast<int64_t>(blocked_singles - 2) * (P.tray_pen / 3)) : 0LL;

        int64_t tpen = ((nL <= 3)
            ? (static_cast<int64_t>(nL) * P.tray_pen)
            : (3LL * P.tray_pen + static_cast<int64_t>(nL - 3) * P.tray_pen * 3 / 2)) + clog_pen;
        int64_t dbon = (allow_ht != 0) ? (static_cast<int64_t>(ns.diam) * P.diam_w) : 0LL;
        int64_t jit = 0;
        if (P.jitter_mask != 0U) {
            uint64_t jh = (ns.rem.w0 ^ ns.rem.w1 ^ (ns.tray_ids * 131ULL) ^ P.seed) * 2654435761ULL;
            jit = static_cast<int64_t>(jh & P.jitter_mask) - static_cast<int64_t>(P.jitter_mask >> 1);
        }
        ns.score = static_cast<int64_t>(ns.ev) - tpen + static_cast<int64_t>(ns.vis_cnt) * P.vis_bon + mb + wh_bon + dbon + jit;

        uint64_t h = hash_state(ns.rem, ns.tray_ids, ns.wh_idx, ns.banked, ns.diam);
        int slot = static_cast<int>(h & static_cast<uint64_t>(ht_mask));
        while (ht_gen[slot] == cur_gen) {
            if (ht_key[slot] == h) {
                int ex_idx = ht_val[slot];
                if (ns.score > nxt_buf[ex_idx].score) nxt_buf[ex_idx] = ns;
                return;
            }
            slot = (slot + 1) & ht_mask;
        }
        if (nxt_cnt < max_nxt) {
            ht_gen[slot] = cur_gen;
            ht_key[slot] = h;
            ht_val[slot] = nxt_cnt;
            nxt_buf[nxt_cnt++] = ns;
        }
    }

    WorkerResult run_beam(const Profile& P, const CandInput& start_in, int64_t wave_deadline_ms) {
        bool use_wh = P.use_own_wh && (allow_wh != 0);
        std::vector<int> exc_w(N);
        for (int i = 0; i < N; ++i) {
            if (depth_w[i] == 0) exc_w[i] = -P.leaf_pen;
            else exc_w[i] = tower_h[i] * P.hw + depth_w[i] * P.dww + b_layers[i] * P.layer_w;
        }

        int max_beam_w = (P.beam_w * beam_mult_pct) / 100;
        if (max_beam_w < 180) max_beam_w = 180;
        if (max_beam_w > 4500) max_beam_w = 4500;
        int eff_beam_w = max_beam_w;

        int rem_total_levels = std::max(1, N - start_in.start_k);
        // Tight cache-friendly capacities: cuts 6-thread peak RAM from ~220MB -> ~52MB (stops Android LMK kills & boosts L2/L3 speed!)
        int max_nxt = std::max(22000, max_beam_w * 12);
        int ht_size = 65536;
        while (ht_size < max_nxt * 2) ht_size <<= 1;
        int ht_mask = ht_size - 1;

        int arena_cap = rem_total_levels * max_beam_w * (use_wh ? 2 : 1) + 65536;
        std::vector<MoveNode> arena;
        arena.reserve(std::min(arena_cap, 262144));
        arena.push_back(MoveNode{0, 0, -1}); // index 0 sentinel
        int arena_len = 1;

        int cur_cap = max_beam_w + 800;
        std::vector<SearchState> cur_buf(cur_cap);
        std::vector<SearchState> nxt_buf(max_nxt);
        std::vector<uint64_t> ht_key(ht_size, 0);
        std::vector<int> ht_val(ht_size, 0);
        std::vector<int> ht_gen(ht_size, 0);
        int cur_gen = 0;

        std::vector<std::vector<SearchState>> ht_jumps;
        if (allow_ht != 0) ht_jumps.resize(N + 1);

        std::vector<int> vis_list(N);
        std::vector<int> eg_cands(64 * 60);
        std::vector<int> eg_pris(64 * 60);
        int wh_push_buf[2];

        SearchState init{};
        init.rem = start_in.start_rem;
        init.vis = start_in.start_vis;
        init.vis_cnt = static_cast<int16_t>(start_in.start_vis.popcount());
        init.tray_ids = start_in.start_tray_ids;
        init.wh_idx = start_in.start_wh_idx;
        init.banked = start_in.start_banked;
        init.diam = start_in.start_diam;

        cur_buf[0] = init;
        int cur_cnt = 1;

        int init_has_wh = (start_in.start_wh_idx >= 0) ? 1 : 0;
        int best_cleared = start_in.start_k;
        int best_eff_tray = tr_len(start_in.start_tray_ids) + init_has_wh;
        SearchState best_state = init;
        bool has_eg_suffix = false;
        std::vector<MoveNode> best_eg_suffix;

        double avg_ms_per_state = 0.0;
        int64_t beam_sum = 0;
        int beam_levels = 0;
        int64_t start_ms = elapsed_ms();
        int64_t target_wave_ms = start_ms + static_cast<int64_t>((wave_deadline_ms - start_ms) * 0.88);

        for (int k = start_in.start_k; k < N; ++k) {
            if (global_solved.load(std::memory_order_relaxed) >= global_stop_target || elapsed_ms() >= wave_deadline_ms) break;

            if (allow_ht != 0 && !ht_jumps[k].empty()) {
                for (const auto& js : ht_jumps[k]) {
                    if (cur_cnt < cur_cap) cur_buf[cur_cnt++] = js;
                }
                ht_jumps[k].clear();
                ht_jumps[k].shrink_to_fit();
            }

            if (cur_cnt == 0) continue;

            if (k >= start_in.start_k + 10 && avg_ms_per_state > 0.00001) {
                int64_t rem_ms = target_wave_ms - elapsed_ms();
                int rem_levels = N - k;
                if (rem_ms <= 35) {
                    eff_beam_w = 140;
                } else {
                    double budget_per_lvl = static_cast<double>(rem_ms) / static_cast<double>(rem_levels);
                    int paced_w = static_cast<int>(budget_per_lvl / avg_ms_per_state);
                    if (paced_w < 140) paced_w = 140;
                    if (paced_w > max_beam_w) paced_w = max_beam_w;
                    if (paced_w < eff_beam_w) eff_beam_w = paced_w;
                    else if (paced_w > eff_beam_w + 60) eff_beam_w = std::min(max_beam_w, eff_beam_w + 60);
                }
            }

            if (cur_cnt > eff_beam_w) {
                partition_top_k(cur_buf.data(), cur_cnt, eff_beam_w);
                cur_cnt = eff_beam_w;
            }

            if (N >= 60 && (k == N - 46 || k == N - 38 || k == N - 30 || k == N - 22 || k == N - 14 || (k == start_in.start_k && N - k <= 46))
                && elapsed_ms() < wave_deadline_ms - 40) {
                int try_n = std::min(cur_cnt, 14);
                std::vector<int> top_idx;
                top_idx.reserve(try_n);
                std::vector<uint8_t> picked(cur_cnt, 0);
                for (int ti = 0; ti < try_n; ++ti) {
                    int best_i = -1;
                    int best_l = 99;
                    int64_t best_s = INT64_MIN;
                    for (int ci = 0; ci < cur_cnt; ++ci) {
                        if (picked[ci]) continue;
                        int cl = tr_len(cur_buf[ci].tray_ids) + (cur_buf[ci].wh_idx >= 0 ? 1 : 0);
                        if (cl < best_l || (cl == best_l && cur_buf[ci].score > best_s)) {
                            best_l = cl;
                            best_s = cur_buf[ci].score;
                            best_i = ci;
                        }
                    }
                    if (best_i == -1) break;
                    picked[best_i] = 1;
                    top_idx.push_back(best_i);
                }

                for (int idx_e : top_idx) {
                    if (global_solved.load(std::memory_order_relaxed) >= global_stop_target || elapsed_ms() >= wave_deadline_ms) break;
                    const SearchState& es = cur_buf[idx_e];
                    int budget = 45000;
                    int end_l = 0;
                    std::unordered_set<uint64_t> eg_seen;
                    eg_seen.reserve(4096);
                    std::vector<MoveNode> suf;
                    suf.reserve(56);
                    if (endgame_dfs(k, 0, es.rem, es.vis, es.tray_ids, es.wh_idx, es.banked, es.diam, use_wh,
                                    budget, end_l, eg_seen, suf, eg_cands.data(), eg_pris.data(), wave_deadline_ms)) {
                        best_cleared = N;
                        best_eff_tray = end_l;
                        best_state = es;
                        has_eg_suffix = true;
                        best_eg_suffix = std::move(suf);
                        global_solved.fetch_add(1, std::memory_order_relaxed);
                        goto DONE_BEAM;
                    }
                }
            }

            beam_sum += cur_cnt;
            ++beam_levels;

            int64_t lvl_t0 = elapsed_ms();
            int nxt_cnt = 0;
            ++cur_gen;

            for (int si = 0; si < cur_cnt; ++si) {
                if ((si & 63) == 0 && (global_solved.load(std::memory_order_relaxed) >= global_stop_target || elapsed_ms() >= wave_deadline_ms))
                    break;

                const SearchState& st = cur_buf[si];
                int vn = 0;
                uint64_t v0 = st.vis.w0; while (v0) { int b = ctz64(v0); v0 &= v0 - 1ULL; vis_list[vn++] = b; }
                uint64_t v1 = st.vis.w1; while (v1) { int b = ctz64(v1); v1 &= v1 - 1ULL; vis_list[vn++] = 64 + b; }
                uint64_t v2 = st.vis.w2; while (v2) { int b = ctz64(v2); v2 &= v2 - 1ULL; vis_list[vn++] = 128 + b; }
                uint64_t v3 = st.vis.w3; while (v3) { int b = ctz64(v3); v3 &= v3 - 1ULL; vis_list[vn++] = 192 + b; }
                uint64_t v4 = st.vis.w4; while (v4) { int b = ctz64(v4); v4 &= v4 - 1ULL; vis_list[vn++] = 256 + b; }

                uint32_t seen_leaf_types = 0U;
                for (int vi = 0; vi < vn; ++vi) {
                    int mi = vis_list[vi];
                    int mt = b_types[mi];
                    if (depth_w[mi] == 0) {
                        uint32_t bit_t = 1U << mt;
                        if (seen_leaf_types & bit_t) continue;
                        seen_leaf_types |= bit_t;
                    }

                    uint64_t nt = 0;
                    bool matched = false;
                    if (!tr_add_or_match(st.tray_ids, mi, nt, matched)) continue;

                    SearchState ns = st;
                    ns.tray_ids = nt;
                    ns.ev = st.ev + exc_w[mi];
                    ns.vis_cnt = static_cast<int16_t>(st.vis_cnt + apply_move(mi, ns.rem, ns.vis));
                    ns.cmd1 = 150; ns.val1 = static_cast<int16_t>(mi);
                    ns.cmd2 = 0; ns.val2 = -1;
                    ns.ht_type = 0;

                    if (matched) {
                        if (mt == 1) ns.diam = static_cast<uint8_t>(ns.diam + 1);
                        if (ns.wh_idx < 0 && ns.banked < 3) ns.banked = static_cast<uint8_t>(ns.banked + 1);
                    }

                    if (ns.wh_idx >= 0) {
                        int cur_wh_t = b_types[ns.wh_idx];
                        int cnt_w = 0;
                        int t_len = tr_len(ns.tray_ids);
                        for (int ti = 0; ti < t_len; ++ti) if (b_types[tr_get(ns.tray_ids, ti)] == cur_wh_t) ++cnt_w;
                        if (cnt_w >= 2) {
                            ns.tray_ids = tr_remove_type(ns.tray_ids, cur_wh_t);
                            ns.cmd2 = 153; ns.val2 = ns.wh_idx;
                            if (cur_wh_t == 1) ns.diam = static_cast<uint8_t>(ns.diam + 1);
                            ns.wh_idx = -1;
                            ns.banked = 0;
                        }
                    }

                    int nc = k + 1;

                    if (allow_ht != 0 && ns.diam >= 5 && !ns.vis.is_empty()) {
                        int avoid_t = (ns.wh_idx >= 0) ? b_types[ns.wh_idx] : -1;
                        bool has_vis_non1 = false;
                        for (int t = 2; t <= max_type; ++t) {
                            if (t != avoid_t && vis_type_cnt(ns.vis, t) > 0) { has_vis_non1 = true; break; }
                        }
                        int base_pid = ns.parent_node_id;
                        if (arena_len + max_type + 4 < arena_cap) {
                            int n1 = arena_len++;
                            arena.push_back(MoveNode{base_pid, ns.cmd1, ns.val1});
                            base_pid = n1;
                            if (ns.cmd2 != 0) {
                                int n2 = arena_len++;
                                arena.push_back(MoveNode{base_pid, ns.cmd2, ns.val2});
                                base_pid = n2;
                            }
                        } else {
                            base_pid = -1;
                        }

                        for (int ht_t = 1; ht_t <= max_type; ++ht_t) {
                            if (has_vis_non1 && (ht_t == 1 || ht_t == avoid_t)) continue;
                            if (vis_type_cnt(ns.vis, ht_t) == 0) continue;

                            SearchState hs = ns;
                            int elim_ev = 0;
                            int elim_cnt = apply_hot_time(ht_t, hs.rem, hs.vis, exc_w.data(), elim_ev);
                            int hnc = nc + elim_cnt;
                            hs.ev = ns.ev + elim_ev;
                            hs.vis_cnt = static_cast<int16_t>(hs.vis.popcount());
                            hs.tray_ids = 0ULL;
                            hs.diam = 0;
                            hs.ht_type = static_cast<int16_t>(ht_t);
                            int h_eff_l = (hs.wh_idx >= 0) ? 1 : 0;

                            if (hnc > best_cleared || (hnc == best_cleared && h_eff_l < best_eff_tray)) {
                                best_cleared = hnc;
                                best_eff_tray = h_eff_l;
                                best_state = hs;
                                has_eg_suffix = false;
                                if (hnc == N && h_eff_l == 0) {
                                    global_solved.fetch_add(1, std::memory_order_relaxed);
                                    goto DONE_BEAM;
                                }
                            }

                            if (hnc < N && base_pid > 0 && arena_len < arena_cap) {
                                int nid_h = arena_len++;
                                arena.push_back(MoveNode{base_pid, 21, static_cast<int16_t>(ht_t)});
                                hs.parent_node_id = nid_h;
                                hs.cmd1 = 0; hs.val1 = -1;
                                hs.cmd2 = 0; hs.val2 = -1;
                                hs.ht_type = 0;
                                hs.score = static_cast<int64_t>(hs.ev) + static_cast<int64_t>(hs.vis_cnt) * P.vis_bon + 25000LL + static_cast<int64_t>(elim_cnt) * 4000LL;
                                int max_htj = std::min(max_beam_w, 700);
                                if (static_cast<int>(ht_jumps[hnc].size()) < max_htj) ht_jumps[hnc].push_back(hs);
                            }
                        }
                        continue;
                    }

                    int nL = tr_len(ns.tray_ids);
                    int eff_l = nL + (ns.wh_idx >= 0 ? 1 : 0);
                    if (nc > best_cleared || (nc == best_cleared && eff_l < best_eff_tray)) {
                        best_cleared = nc;
                        best_eff_tray = eff_l;
                        best_state = ns;
                        has_eg_suffix = false;
                        if (nc == N && nL <= 5 && ns.wh_idx < 0) {
                            global_solved.fetch_add(1, std::memory_order_relaxed);
                            goto DONE_BEAM;
                        }
                    }

                    if (nc < N && ns.vis_cnt > 0) {
                        insert_if_alive(ns, P, use_wh, cur_gen, ht_mask, max_nxt, nxt_buf, ht_key, ht_val, ht_gen, nxt_cnt);
                    }

                    if (use_wh && ns.wh_idx < 0 && ns.banked >= 3 && nL >= 5 && ns.cmd2 == 0 && nc < N - 4 && ns.vis_cnt > 0) {
                        int p_cnt = pick_wh_push(ns.tray_ids, ns.vis, wh_push_buf);
                        for (int pi = 0; pi < p_cnt; ++pi) {
                            SearchState ps = ns;
                            int pid = wh_push_buf[pi];
                            ps.tray_ids = tr_remove_id(ns.tray_ids, pid);
                            ps.wh_idx = static_cast<int16_t>(pid);
                            ps.banked = 0;
                            ps.cmd2 = 16;
                            ps.val2 = static_cast<int16_t>(pid);
                            insert_if_alive(ps, P, use_wh, cur_gen, ht_mask, max_nxt, nxt_buf, ht_key, ht_val, ht_gen, nxt_cnt);
                        }
                    }
                }
            }

            int64_t lvl_ms = elapsed_ms() - lvl_t0;
            if (cur_cnt >= 50 && lvl_ms >= 1) {
                double sample = static_cast<double>(lvl_ms) / static_cast<double>(cur_cnt);
                avg_ms_per_state = (avg_ms_per_state == 0.0) ? sample : (avg_ms_per_state * 0.72 + sample * 0.28);
            }

            int keep = nxt_cnt;
            if (keep > eff_beam_w) {
                partition_top_k(nxt_buf.data(), nxt_cnt, eff_beam_w);
                keep = eff_beam_w;
            }

            for (int i = 0; i < keep; ++i) {
                int p = nxt_buf[i].parent_node_id;
                if (nxt_buf[i].cmd1 != 0 && arena_len < arena_cap) {
                    int n1 = arena_len++;
                    arena.push_back(MoveNode{p, nxt_buf[i].cmd1, nxt_buf[i].val1});
                    p = n1;
                }
                if (nxt_buf[i].cmd2 != 0 && arena_len < arena_cap) {
                    int n2 = arena_len++;
                    arena.push_back(MoveNode{p, nxt_buf[i].cmd2, nxt_buf[i].val2});
                    p = n2;
                }
                nxt_buf[i].parent_node_id = p;
                nxt_buf[i].cmd1 = 0; nxt_buf[i].val1 = -1;
                nxt_buf[i].cmd2 = 0; nxt_buf[i].val2 = -1;
                cur_buf[i] = nxt_buf[i];
            }
            cur_cnt = keep;
        }

        // Final-Frontier Deep Backtrack: if beam came close to FULL clear and time remains, exhaustively bridge the final gap!
        if (N >= 60 && best_cleared < N && best_cleared >= N - 50 && global_solved.load(std::memory_order_relaxed) < global_stop_target && elapsed_ms() < wave_deadline_ms - 35) {
            int rem_k = best_state.rem.popcount();
            if (rem_k < N && N - rem_k <= 52) {
                int rescue_budget = 80000;
                int end_l = 0;
                std::unordered_set<uint64_t> eg_seen;
                eg_seen.reserve(8192);
                std::vector<MoveNode> suf;
                suf.reserve(64);
                // Materialize best_state pending cmd1/cmd2 into arena so suffix builds cleanly
                SearchState base_st = best_state;
                int p = base_st.parent_node_id;
                if (base_st.cmd1 != 0 && arena_len < arena_cap) {
                    int n1 = arena_len++;
                    arena.push_back(MoveNode{p, base_st.cmd1, base_st.val1});
                    p = n1;
                }
                if (base_st.cmd2 != 0 && arena_len < arena_cap) {
                    int n2 = arena_len++;
                    arena.push_back(MoveNode{p, base_st.cmd2, base_st.val2});
                    p = n2;
                }
                if (base_st.ht_type > 0 && arena_len < arena_cap) {
                    int nh = arena_len++;
                    arena.push_back(MoveNode{p, 21, base_st.ht_type});
                    p = nh;
                }
                base_st.parent_node_id = p;
                base_st.cmd1 = 0; base_st.val1 = -1;
                base_st.cmd2 = 0; base_st.val2 = -1;
                base_st.ht_type = 0;
                if (endgame_dfs(rem_k, 0, base_st.rem, base_st.vis, base_st.tray_ids, base_st.wh_idx, base_st.banked, base_st.diam, use_wh,
                                rescue_budget, end_l, eg_seen, suf, eg_cands.data(), eg_pris.data(), wave_deadline_ms)) {
                    best_cleared = N;
                    best_eff_tray = end_l;
                    best_state = base_st;
                    has_eg_suffix = true;
                    best_eg_suffix = std::move(suf);
                    global_solved.fetch_add(1, std::memory_order_relaxed);
                }
            }
        }

    DONE_BEAM:
        WorkerResult wr;
        wr.cand_id = start_in.cand_id;
        wr.cleared = best_cleared;
        wr.eff_tray_len = best_eff_tray;
        wr.avg_beam = (beam_levels > 0) ? static_cast<int>(beam_sum / beam_levels) : 0;
        wr.profile_name = P.name;
        wr.path = build_path(arena, best_state, has_eg_suffix ? &best_eg_suffix : nullptr);
        return wr;
    }

    WorkerResult pick_best(const WorkerResult& a, const WorkerResult& b) const {
        bool a_full = (a.cleared == N && a.eff_tray_len <= 5);
        bool b_full = (b.cleared == N && b.eff_tray_len <= 5);
        if (b_full && !a_full) return b;
        if (a_full && !b_full) return a;
        if (b.cleared > a.cleared || (b.cleared == a.cleared && b.eff_tray_len < a.eff_tray_len)) return b;
        return a;
    }

    template <typename Fn>
    void parallel_for(int count, Fn&& fn) const {
        int threads = std::max(1, std::min(count, max_threads));
        if (threads <= 1) {
            for (int i = 0; i < count; ++i) fn(i);
            return;
        }
        std::atomic<int> next_idx{0};
        std::vector<std::thread> pool;
        pool.reserve(threads);
        for (int t = 0; t < threads; ++t) {
            pool.emplace_back([&]() {
                while (true) {
                    int idx = next_idx.fetch_add(1, std::memory_order_relaxed);
                    if (idx >= count) break;
                    fn(idx);
                }
            });
        }
        for (auto& th : pool) th.join();
    }

    void append_path_with_fallbacks(std::ostringstream& out, const std::vector<MoveNode>& path) const {
        Bits5 rem{};
        Bits5 vis = init_vis;
        for (const auto& m : path) {
            if (m.cmd == 150) {
                apply_move(m.val, rem, vis);
                out << "150 " << m.val << "\n";
            } else if (m.cmd == 16 || m.cmd == 153) {
                out << static_cast<int>(m.cmd) << " " << m.val << "\n";
            } else if (m.cmd == 21) {
                int chosen = m.val;
                std::vector<int> fbs;
                for (int t = 2; t <= max_type; ++t) {
                    if (t != chosen && vis_type_cnt(vis, t) > 0) fbs.push_back(t);
                }
                if (chosen != 1 && vis_type_cnt(vis, 1) > 0) fbs.push_back(1);
                int dummy_ev = 0;
                apply_hot_time(chosen, rem, vis, nullptr, dummy_ev);
                out << "21 " << chosen;
                int lim = std::min(static_cast<int>(fbs.size()), 5);
                for (int fi = 0; fi < lim; ++fi) out << " " << fbs[fi];
                out << "\n";
            }
        }
    }
};

} // namespace

std::string solve_from_text(const std::string& input) {
    BoardCtx ctx;
    ctx.t0 = std::chrono::steady_clock::now();

    std::istringstream in(input);
    if (!(in >> ctx.mode >> ctx.N >> ctx.allow_ht >> ctx.allow_wh >> ctx.timeout_ms >> ctx.beam_mult_pct >> ctx.wave_count >> ctx.max_threads)) {
        return "";
    }
    if (ctx.N <= 0 || ctx.N > 320) return "";

    int hw_cores = static_cast<int>(std::thread::hardware_concurrency());
    if (hw_cores <= 0) hw_cores = 4;
    if (ctx.max_threads <= 0) ctx.max_threads = std::max(2, std::min(6, hw_cores - 1));

    ctx.b_layers.resize(ctx.N);
    ctx.b_rows.resize(ctx.N);
    ctx.b_cols.resize(ctx.N);
    ctx.b_types.resize(ctx.N);
    ctx.max_type = 1;
    for (int i = 0; i < ctx.N; ++i) {
        in >> ctx.b_layers[i] >> ctx.b_rows[i] >> ctx.b_cols[i] >> ctx.b_types[i];
        if (ctx.b_types[i] > ctx.max_type) ctx.max_type = ctx.b_types[i];
    }

    // UNIVERSAL 4-PASS AUTO-ADAPTIVE VISIBILITY HITBOX DETECTOR
    int tile_h = 999999, tile_w = 999999;
    for (int i = 0; i < ctx.N; ++i) {
        for (int j = i + 1; j < ctx.N; ++j) {
            if (ctx.b_layers[i] == ctx.b_layers[j]) {
                int dr = std::abs(ctx.b_rows[i] - ctx.b_rows[j]);
                int dc = std::abs(ctx.b_cols[i] - ctx.b_cols[j]);
                if (dc == 0 && dr > 0 && dr < tile_h) tile_h = dr;
                if (dr == 0 && dc > 0 && dc < tile_w) tile_w = dc;
            }
        }
    }
    if (tile_h > 22 && tile_w <= 28) {
        for (int i = 0; i < ctx.N; ++i) {
            for (int j = i + 1; j < ctx.N; ++j) {
                if (ctx.b_layers[i] == ctx.b_layers[j]) {
                    int dr = std::abs(ctx.b_rows[i] - ctx.b_rows[j]);
                    int dc = std::abs(ctx.b_cols[i] - ctx.b_cols[j]);
                    if (dc < tile_w && dr > 0 && dr < tile_h) tile_h = dr;
                }
            }
        }
    }
    if (tile_w > 24 && tile_h <= 24) {
        for (int i = 0; i < ctx.N; ++i) {
            for (int j = i + 1; j < ctx.N; ++j) {
                if (ctx.b_layers[i] == ctx.b_layers[j]) {
                    int dr = std::abs(ctx.b_rows[i] - ctx.b_rows[j]);
                    int dc = std::abs(ctx.b_cols[i] - ctx.b_cols[j]);
                    if (dr < tile_h && dc > 0 && dc < tile_w) tile_w = dc;
                }
            }
        }
    }
    if (tile_h > 22) {
        if (tile_h < 100 && (tile_h % 2 == 0) && (tile_h / 2 >= 10) && (tile_h / 2 <= 20)) tile_h /= 2;
        else tile_h = 16;
    }
    if (tile_h < 6) tile_h = 16;
    if (tile_w > 24) {
        if (tile_w < 100 && (tile_w % 2 == 0) && (tile_w / 2 >= 10) && (tile_w / 2 <= 24)) tile_w /= 2;
        else tile_w = 20;
    }
    if (tile_w < 6) tile_w = 20;
    ctx.tile_h = tile_h;
    ctx.tile_w = tile_w;

    ctx.covers.assign(ctx.N, Bits5{});
    ctx.covered_by.assign(ctx.N, Bits5{});
    ctx.type_mask.assign(ctx.max_type + 2, Bits5{});

    for (int i = 0; i < ctx.N; ++i) ctx.type_mask[ctx.b_types[i]].set(i);
    for (int i = 0; i < ctx.N; ++i) {
        for (int j = 0; j < ctx.N; ++j) {
            if (i != j && ctx.b_layers[i] > ctx.b_layers[j]) {
                if (std::abs(ctx.b_rows[i] - ctx.b_rows[j]) < tile_h && std::abs(ctx.b_cols[i] - ctx.b_cols[j]) < tile_w) {
                    ctx.covers[j].set(i);
                    ctx.covered_by[i].set(j);
                }
            }
        }
    }

    ctx.init_vis = Bits5{};
    for (int i = 0; i < ctx.N; ++i) if (ctx.covers[i].is_empty()) ctx.init_vis.set(i);
    ctx.init_vis_cnt = ctx.init_vis.popcount();

    std::vector<int> ord(ctx.N);
    for (int i = 0; i < ctx.N; ++i) ord[i] = i;
    std::sort(ord.begin(), ord.end(), [&](int a, int b) { return ctx.b_layers[a] < ctx.b_layers[b]; });

    std::vector<Bits5> desc_mask(ctx.N);
    ctx.tower_h.assign(ctx.N, 0);
    ctx.depth_w.assign(ctx.N, 0);
    for (int oi = 0; oi < ctx.N; ++oi) {
        int i = ord[oi];
        const Bits5& cb = ctx.covered_by[i];
        Bits5 dm = cb;
        int mh = 0;
        uint64_t u0 = cb.w0; while (u0) { int b = ctz64(u0); u0 &= u0 - 1ULL; dm.w0 |= desc_mask[b].w0; dm.w1 |= desc_mask[b].w1; dm.w2 |= desc_mask[b].w2; dm.w3 |= desc_mask[b].w3; dm.w4 |= desc_mask[b].w4; if (ctx.tower_h[b] + 1 > mh) mh = ctx.tower_h[b] + 1; }
        uint64_t u1 = cb.w1; while (u1) { int b = ctz64(u1); u1 &= u1 - 1ULL; int j = 64 + b; dm.w0 |= desc_mask[j].w0; dm.w1 |= desc_mask[j].w1; dm.w2 |= desc_mask[j].w2; dm.w3 |= desc_mask[j].w3; dm.w4 |= desc_mask[j].w4; if (ctx.tower_h[j] + 1 > mh) mh = ctx.tower_h[j] + 1; }
        uint64_t u2 = cb.w2; while (u2) { int b = ctz64(u2); u2 &= u2 - 1ULL; int j = 128 + b; dm.w0 |= desc_mask[j].w0; dm.w1 |= desc_mask[j].w1; dm.w2 |= desc_mask[j].w2; dm.w3 |= desc_mask[j].w3; dm.w4 |= desc_mask[j].w4; if (ctx.tower_h[j] + 1 > mh) mh = ctx.tower_h[j] + 1; }
        uint64_t u3 = cb.w3; while (u3) { int b = ctz64(u3); u3 &= u3 - 1ULL; int j = 192 + b; dm.w0 |= desc_mask[j].w0; dm.w1 |= desc_mask[j].w1; dm.w2 |= desc_mask[j].w2; dm.w3 |= desc_mask[j].w3; dm.w4 |= desc_mask[j].w4; if (ctx.tower_h[j] + 1 > mh) mh = ctx.tower_h[j] + 1; }
        uint64_t u4 = cb.w4; while (u4) { int b = ctz64(u4); u4 &= u4 - 1ULL; int j = 256 + b; dm.w0 |= desc_mask[j].w0; dm.w1 |= desc_mask[j].w1; dm.w2 |= desc_mask[j].w2; dm.w3 |= desc_mask[j].w3; dm.w4 |= desc_mask[j].w4; if (ctx.tower_h[j] + 1 > mh) mh = ctx.tower_h[j] + 1; }
        desc_mask[i] = dm;
        ctx.tower_h[i] = mh;
        ctx.depth_w[i] = dm.popcount();
    }

    if (ctx.type_mask[1].popcount() < 15 && ctx.mode == 0) ctx.allow_ht = 0;

    std::ostringstream out;
    if (ctx.mode == 0) {
        CandInput root_in{};
        root_in.start_vis = ctx.init_vis;

        std::vector<Profile> wave1;
        wave1.reserve(6);
        if (ctx.N < 40) {
            wave1.push_back({240, 1100, 120, 6000, 20000, 3800, 12000, 0, 16000, 0U, 1U, false, "Stage1-Fast"});
        } else if (ctx.allow_wh != 0) {
            // Trio Leader Solo-First + Own Warehouse (16/153) — boosted cache-tight beams
            wave1.push_back({2200, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, 0U, 11U, true,  "W1-WH-FreeVis"});
            wave1.push_back({2200, 1500,  80,  7000, 16000, 4500, 10000, 200, 16000, 0U, 22U, true,  "W1-WH-MaxOpen"});
            wave1.push_back({2200,  800, 200,  9000, 26000, 2600, 18000,   0, 16000, 0U, 33U, true,  "W1-WH-DWBank"});
            wave1.push_back({2200,  300, 260, 12000, 28000, 2400, 20000,   0, 16000, 0U, 44U, true,  "W1-WH-DeepCore"});
            wave1.push_back({2200, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, 0U, 55U, false, "W1-Pure-FreeVis"});
            wave1.push_back({2200, 1300, 110,  8000, 22000, 3200, 15000, 300, 28000, 0U, 66U, true,  "W1-WH-TopLayer"});
        } else {
            // Solo 4-Wave 24-Profile Deep Full-Clear Engine
            wave1.push_back({2400, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, 0U, 11U, false, "W1-FreeVis"});
            wave1.push_back({2400, 1500,  80,  7000, 16000, 4500, 10000, 200, 16000, 0U, 22U, false, "W1-MaxOpen"});
            wave1.push_back({2400,  800, 200,  9000, 26000, 2600, 18000,   0, 16000, 0U, 33U, false, "W1-DWBank"});
            wave1.push_back({2400,  500, 180,  5000, 32000, 2200, 22000,   0, 16000, 0U, 44U, false, "W1-CleanTray"});
            wave1.push_back({2400,  300, 260, 12000, 28000, 2400, 20000,   0, 16000, 0U, 55U, false, "W1-DeepCore"});
            wave1.push_back({2400, 1300, 110,  8000, 22000, 3200, 15000, 300, 28000, 0U, 66U, false, "W1-TopDiam"});
        }

        int w1_pct = (ctx.wave_count >= 4) ? 30 : (ctx.wave_count >= 3 ? 38 : 62);
        int64_t w1_deadline = (ctx.N < 40 || ctx.wave_count <= 1)
            ? static_cast<int64_t>(ctx.timeout_ms)
            : static_cast<int64_t>((ctx.timeout_ms * w1_pct) / 100);

        std::vector<WorkerResult> res1(wave1.size());
        ctx.parallel_for(static_cast<int>(wave1.size()), [&](int pi) {
            res1[pi] = ctx.run_beam(wave1[pi], root_in, w1_deadline);
        });
        WorkerResult best = res1[0];
        for (size_t i = 1; i < res1.size(); ++i) best = ctx.pick_best(best, res1[i]);

        if (ctx.N >= 40 && ctx.wave_count >= 2 && ctx.global_solved.load() == 0 && ctx.elapsed_ms() < ctx.timeout_ms - 550) {
            int w2_pct = (ctx.wave_count >= 4) ? 56 : (ctx.wave_count >= 3 ? 70 : 100);
            int64_t w2_deadline = static_cast<int64_t>((ctx.timeout_ms * w2_pct) / 100);
            bool wh = (ctx.allow_wh != 0);
            int bw = wh ? 1900 : 2200;
            std::vector<Profile> wave2 = {
                {bw, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, 16383U, 101U, wh, "W2-JitFree"},
                {bw, 1500,  80,  7000, 16000, 4500, 10000, 200, 16000, 16383U, 202U, wh, "W2-JitOpen"},
                {bw,  700, 220, 11000, 24000, 3000, 16000, 100, 16000, 16383U, 303U, wh, "W2-JitDW"},
                {bw,  900, 150,  4000, 38000, 1800, 28000,   0, 16000,  8191U, 404U, wh, "W2-UltraClean"},
                {bw, 1800,  60,  8000, 14000, 5200,  8000, 400, 16000, 16383U, 505U, wh, "W2-HyperTower"},
                {bw,  200, 300, 14000, 22000, 3400, 14000,   0, 16000, 16383U, 606U, wh, "W2-PureExcav"}
            };
            std::vector<WorkerResult> res2(wave2.size());
            ctx.parallel_for(static_cast<int>(wave2.size()), [&](int pi) {
                res2[pi] = ctx.run_beam(wave2[pi], root_in, w2_deadline);
            });
            for (const auto& r : res2) best = ctx.pick_best(best, r);
        }

        if (ctx.N >= 40 && ctx.wave_count >= 3 && ctx.global_solved.load() == 0 && ctx.elapsed_ms() < ctx.timeout_ms - 450) {
            int64_t w3_deadline = (ctx.wave_count >= 4)
                ? static_cast<int64_t>((ctx.timeout_ms * 80) / 100)
                : static_cast<int64_t>(ctx.timeout_ms);
            bool wh = (ctx.allow_wh != 0);
            int bw3 = wh ? 1800 : 2000;
            std::vector<Profile> wave3 = {
                {bw3, 1100, 140,  7000, 18000, 4000, 14000, 150, 45000, 16383U,  707U, wh, "W3-DiamondRush"},
                {bw3, 1400, 160, 22000, 22000, 4200, 14000, 200, 20000, 16383U,  808U, wh, "W3-ZeroLeaf"},
                {bw3,  600, 160,  3000, 42000, 1600, 34000,   0, 16000, 16383U,  909U, wh, "W3-MaxMatch"},
                {bw3,  400, 280, 12000, 28000, 2600, 20000,   0, 24000, 32767U, 1010U, wh, "W3-JitCore"},
                {bw3, 1600, 100,  6000, 16000, 4800, 12000, 350, 32000, 32767U, 1111U, wh, "W3-JitTower"},
                {bw3, 1000, 150,  8000, 24000, 3400, 16000, 100, 20000, 65535U, 1212U, wh, "W3-ChaosJit"}
            };
            std::vector<WorkerResult> res3(wave3.size());
            ctx.parallel_for(static_cast<int>(wave3.size()), [&](int pi) {
                res3[pi] = ctx.run_beam(wave3[pi], root_in, w3_deadline);
            });
            for (const auto& r : res3) best = ctx.pick_best(best, r);
        }

        if (ctx.N >= 40 && ctx.wave_count >= 4 && ctx.global_solved.load() == 0 && ctx.elapsed_ms() < ctx.timeout_ms - 350) {
            bool wh = (ctx.allow_wh != 0);
            int bw4 = wh ? 1800 : 2100;
            std::vector<Profile> wave4 = {
                {bw4,  150, 340, 18000, 26000, 3200, 18000,   0, 24000, 32767U, 1313U, wh, "W4-HyperDeep"},
                {bw4,  850, 170,  4000, 48000, 2000, 38000,   0, 18000, 16383U, 1414U, wh, "W4-TrayGuard"},
                {bw4, 1250, 130,  9000, 20000, 4400, 15000, 250, 55000, 32767U, 1515U, wh, "W4-DiamondBurst"},
                {bw4, 1700, 110, 28000, 30000, 4600, 22000, 300, 22000, 32767U, 1616U, wh, "W4-AntiDeadlock"},
                {bw4, 1000, 180,  7500, 24000, 3600, 16000, 120, 26000, 65535U, 1717U, wh, "W4-BalancedJit"},
                {bw4,  500, 240, 10000, 22000, 4200, 14000, 450, 36000, 65535U, 1818U, wh, "W4-ChaosRescue"}
            };
            std::vector<WorkerResult> res4(wave4.size());
            ctx.parallel_for(static_cast<int>(wave4.size()), [&](int pi) {
                res4[pi] = ctx.run_beam(wave4[pi], root_in, static_cast<int64_t>(ctx.timeout_ms));
            });
            for (const auto& r : res4) best = ctx.pick_best(best, r);
        }

        out << "RESULT " << best.cleared << " " << ctx.N << " " << best.eff_tray_len << " "
            << best.profile_name << " " << ctx.elapsed_ms() << " "
            << tile_h << "x" << tile_w << " " << best.avg_beam << "\n";
        ctx.append_path_with_fallbacks(out, best.path);
    } else {
        // MODE 1: PARALLEL CO-OP CONTINUATION BATCH
        int num_cands = 0;
        in >> num_cands;
        std::vector<CandInput> cands(num_cands);
        for (int ci = 0; ci < num_cands; ++ci) {
            int cid = 0, rem_cnt = 0, tr_len_in = 0, diam = 0, banked = 0;
            in >> cid >> rem_cnt >> tr_len_in >> diam >> banked;
            Bits5 rem{};
            for (int r = 0; r < rem_cnt; ++r) {
                int bi = 0;
                in >> bi;
                rem.set(bi);
            }
            Bits5 vis{};
            for (int bi = 0; bi < ctx.N; ++bi) {
                if (!rem.get(bi) && ctx.is_uncovered(bi, rem)) vis.set(bi);
            }
            std::vector<int> tr_ids_arr(tr_len_in);
            for (int ti = 0; ti < tr_len_in; ++ti) in >> tr_ids_arr[ti];
            cands[ci].cand_id = cid;
            cands[ci].start_k = rem.popcount();
            cands[ci].start_rem = rem;
            cands[ci].start_vis = vis;
            cands[ci].start_tray_ids = ctx.pack_tray_ids_sorted(tr_ids_arr);
            cands[ci].start_wh_idx = -1;
            cands[ci].start_banked = static_cast<uint8_t>(banked);
            cands[ci].start_diam = static_cast<uint8_t>(diam);
        }

        uint32_t j_mask = (ctx.wave_count != 0) ? 16383U : 0U;
        std::vector<Profile> coop_profs = {
            {1500, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, j_mask, 111U, true,  "Coop-WH-FreeVis"},
            {1500, 1500,  80,  7000, 16000, 4500, 10000, 200, 16000, j_mask, 222U, false, "Coop-Clean-MaxOpen"},
            {1500,  800, 200,  9000, 26000, 2600, 18000,   0, 16000, j_mask, 333U, true,  "Coop-WH-DWBank"},
            {1500,  500, 180,  5000, 32000, 2200, 22000,   0, 16000, j_mask, 444U, false, "Coop-Clean-Tray"},
            {1500,  300, 260, 12000, 28000, 2400, 20000,   0, 16000, j_mask, 555U, true,  "Coop-WH-DeepCore"},
            {1500, 1300, 110,  8000, 22000, 3200, 15000, 300, 16000, j_mask, 666U, true,  "Coop-WH-TopLayer"}
        };

        ctx.global_stop_target = std::min(2, std::max(1, num_cands));
        std::vector<WorkerResult> outs(num_cands);
        ctx.parallel_for(num_cands, [&](int ci) {
            outs[ci] = ctx.run_beam(coop_profs[ci % coop_profs.size()], cands[ci], static_cast<int64_t>(ctx.timeout_ms));
        });

        out << "BATCH " << num_cands << " " << ctx.elapsed_ms() << " " << tile_h << "x" << tile_w << "\n";
        for (int ci = 0; ci < num_cands; ++ci) {
            const auto& r = outs[ci];
            out << "CAND " << r.cand_id << " " << r.cleared << " " << r.eff_tray_len << " " << r.path.size() << "\n";
            for (const auto& m : r.path) {
                out << static_cast<int>(m.cmd) << " " << m.val << "\n";
            }
        }
    }

    return out.str();
}

} // namespace alpaca
