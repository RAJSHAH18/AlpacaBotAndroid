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
#include <vector>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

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
    std::vector<MoveNode> prefix_path;
};

struct WorkerResult {
    int cand_id = 0;
    int cleared = 0;
    int eff_tray_len = 99;
    int avg_beam = 0;
    std::string profile_name;
    std::vector<MoveNode> path;
};

// Zero-allocation flat open-addressed hash table for high-speed Endgame Exact DFS
struct FlatDfsTable {
    static constexpr int SIZE = 131072;
    static constexpr int MASK = SIZE - 1;
    std::vector<uint64_t> keys;
    std::vector<uint32_t> gens;
    uint32_t gen = 0;

    FlatDfsTable() : keys(SIZE, 0ULL), gens(SIZE, 0U) {}

    inline void reset() {
        ++gen;
        if (gen == 0U) {
            std::fill(gens.begin(), gens.end(), 0U);
            gen = 1U;
        }
    }

    inline bool insert(uint64_t h) {
        int slot = static_cast<int>(h & MASK);
        for (int probe = 0; probe < 12; ++probe) {
            if (gens[slot] != gen) {
                gens[slot] = gen;
                keys[slot] = h;
                return true;
            }
            if (keys[slot] == h) return false;
            slot = (slot + 1) & MASK;
        }
        // Evict last probed slot if dense (keeps O(1) bounded speed)
        keys[slot] = h;
        return true;
    }
};

struct BoardCtx {
    int mode = 0;
    int N = 0;
    int allow_ht = 0;
    int allow_wh = 0;
    int timeout_ms = 12000;
    int beam_mult_pct = 100;
    int wave_count = 4;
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
    std::vector<int> cb_off;
    std::vector<int> cb_flat;
    std::vector<Bits5> type_mask;
    std::vector<int> depth_w;
    std::vector<int> tower_h;
    std::vector<int> anc_cnt;
    Bits5 init_vis{};
    int init_vis_cnt = 0;

    std::chrono::steady_clock::time_point t0;
    std::atomic<int> global_solved{0};
    int global_stop_target = 1;

    inline int64_t elapsed_ms() const {
        auto now = std::chrono::steady_clock::now();
        return std::chrono::duration_cast<std::chrono::milliseconds>(now - t0).count();
    }

    inline int64_t elapsed_us() const {
        auto now = std::chrono::steady_clock::now();
        return std::chrono::duration_cast<std::chrono::microseconds>(now - t0).count();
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
#if defined(__aarch64__)
        uint64x2_t c01 = vld1q_u64(&c.w0);
        uint64x2_t r01 = vld1q_u64(&rem.w0);
        uint64x2_t c23 = vld1q_u64(&c.w2);
        uint64x2_t r23 = vld1q_u64(&rem.w2);
        uint64x2_t acc = vorrq_u64(vbicq_u64(c01, r01), vbicq_u64(c23, r23));
        uint64_t comb = vgetq_lane_u64(acc, 0) | vgetq_lane_u64(acc, 1) | (c.w4 & ~rem.w4);
        return comb == 0ULL;
#else
        return ((c.w0 & ~rem.w0) | (c.w1 & ~rem.w1) | (c.w2 & ~rem.w2)
              | (c.w3 & ~rem.w3) | (c.w4 & ~rem.w4)) == 0ULL;
#endif
    }

    inline int vis_type_cnt(const Bits5& vis, int t) const {
        const Bits5& tm = type_mask[t];
#if defined(__aarch64__)
        uint64x2_t a01 = vandq_u64(vld1q_u64(&vis.w0), vld1q_u64(&tm.w0));
        uint64x2_t a23 = vandq_u64(vld1q_u64(&vis.w2), vld1q_u64(&tm.w2));
        uint8x16_t cnt = vaddq_u8(vcntq_u8(vreinterpretq_u8_u64(a01)), vcntq_u8(vreinterpretq_u8_u64(a23)));
        return static_cast<int>(vaddlvq_u8(cnt)) + popcount64(vis.w4 & tm.w4);
#else
        return popcount64(vis.w0 & tm.w0) + popcount64(vis.w1 & tm.w1)
             + popcount64(vis.w2 & tm.w2) + popcount64(vis.w3 & tm.w3)
             + popcount64(vis.w4 & tm.w4);
#endif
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

    // Ultra-fast compact CSR adjacency visibility update when rem ALREADY has bit `mi` set
    inline int apply_vis_after_rem(int mi, const Bits5& rem, Bits5& vis) const {
        vis.clr(mi);
        int added = 0;
        int beg = cb_off[mi];
        int end = cb_off[mi + 1];
        for (int p = beg; p < end; ++p) {
            int b = cb_flat[p];
            if (!rem.get(b) && !vis.get(b) && is_uncovered(b, rem)) {
                vis.set(b);
                ++added;
            }
        }
        return added - 1;
    }

    inline int apply_move(int mi, Bits5& rem, Bits5& vis) const {
        rem.set(mi);
        return apply_vis_after_rem(mi, rem, vis);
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
        eg_pris[base_off + cn] = (eff_c >= 2 ? 120000 : (c == 1 ? 55000 : 10000)) + depth_w[mi] * 120 + tower_h[mi] * 320;
        ++cn;
    }

    bool endgame_dfs(int k, int depth, Bits5 rem, Bits5 vis, uint64_t tr_ids, int16_t wh_idx,
                     uint8_t banked, uint8_t diam, bool use_wh, int& budget, int& end_tray_len,
                     FlatDfsTable& seen, std::vector<MoveNode>& suffix,
                     int* eg_cands, int* eg_pris, int64_t deadline_ms) const {
        if (k == N) {
            int fin_l = tr_len(tr_ids);
            if (fin_l <= 5 && wh_idx < 0) { end_tray_len = fin_l; return true; }
            return false;
        }
        if (budget <= 0 || depth >= 68) return false;
        if (global_solved.load(std::memory_order_relaxed) >= global_stop_target) return false;
        if ((budget & 255) == 0 && elapsed_ms() >= deadline_ms) return false;
        --budget;

        int L = tr_len(tr_ids);
        // Airtight 100% mathematical deadlock prune:
        // If 5 singletons in tray & zero visible matches & no warehouse push -> next move creates 6 singletons (guaranteed dead!)
        if (L == 5 && wh_idx < 0 && !(use_wh && banked >= 3)) {
            bool has_pair = false;
            bool any_vis = false;
            for (int ti = 0; ti < 5; ) {
                int xt = b_types[tr_get(tr_ids, ti)];
                int xc = 1;
                while (ti + xc < 5 && b_types[tr_get(tr_ids, ti + xc)] == xt) ++xc;
                ti += xc;
                if (xc >= 2) { has_pair = true; break; }
                if (!any_vis && vis_type_cnt(vis, xt) > 0) any_vis = true;
            }
            if (!has_pair && !any_vis) return false;
        }

        uint64_t h = hash_state(rem, tr_ids, wh_idx, banked, diam);
        if (!seen.insert(h)) return false;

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

    // Stratified Diversity Partition: keeps top 80% by heuristic score + top 20% from remainder by deep-excavation diversity!
    static void partition_diverse_top_k(SearchState* arr, int count, int k) {
        if (count <= k) return;
        int main_k = (k * 80) / 100;
        if (main_k < 1) main_k = 1;
        partition_top_k(arr, count, main_k);
        int div_k = k - main_k;
        int rem_n = count - main_k;
        if (div_k <= 0 || rem_n <= div_k) return;

        // Re-score remainder purely by structural excavation + visibility diversity so deep-tower branches survive!
        SearchState* rem_ptr = arr + main_k;
        for (int i = 0; i < rem_n; ++i) {
            int L = tr_len(rem_ptr[i].tray_ids);
            rem_ptr[i].score = static_cast<int64_t>(rem_ptr[i].ev) * 2LL
                             + static_cast<int64_t>(rem_ptr[i].vis_cnt) * 6500LL
                             + static_cast<int64_t>(rem_ptr[i].diam) * 24000LL
                             - static_cast<int64_t>(L) * 7500LL;
        }
        partition_top_k(rem_ptr, rem_n, div_k);
    }

    std::vector<MoveNode> build_path(const std::vector<MoveNode>& arena, const SearchState& final_st,
                                     const std::vector<MoveNode>* eg_suffix,
                                     const std::vector<MoveNode>* prefix_path) const {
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
        if (prefix_path && !prefix_path->empty()) {
            std::vector<MoveNode> full;
            full.reserve(prefix_path->size() + path.size() + (eg_suffix ? eg_suffix->size() : 0));
            full.insert(full.end(), prefix_path->begin(), prefix_path->end());
            full.insert(full.end(), path.begin(), path.end());
            if (eg_suffix) full.insert(full.end(), eg_suffix->begin(), eg_suffix->end());
            return full;
        }
        if (eg_suffix) {
            path.insert(path.end(), eg_suffix->begin(), eg_suffix->end());
        }
        return path;
    }

    // Fused single-pass liveness + score calculation (calls vis_type_cnt AT MOST ONCE per distinct tray type!)
    inline bool score_if_alive(SearchState& ns, const Profile& P, bool use_wh) const {
        int nL = tr_len(ns.tray_ids);
        int wh_t = (ns.wh_idx >= 0) ? b_types[ns.wh_idx] : -1;
        int mb = 0;
        bool has_live_pair6 = false;
        bool has_any_pair = false;
        bool any_tray_vis = false;
        int t_wh_cnt = 0;
        int blocked_singles = 0;
        int blocked_pairs = 0;

        for (int ti = 0; ti < nL; ) {
            int xt = b_types[tr_get(ns.tray_ids, ti)];
            int xc = 1;
            while (ti + xc < nL && b_types[tr_get(ns.tray_ids, ti + xc)] == xt) ++xc;
            ti += xc;
            if (xt == wh_t) t_wh_cnt = xc;
            int vtc = vis_type_cnt(ns.vis, xt);
            if (vtc > 0) any_tray_vis = true;
            if (xc == 2) {
                has_any_pair = true;
                if (vtc >= 1) { mb += P.match_w * 2; has_live_pair6 = true; }
                else { mb -= (P.match_w / 2); ++blocked_pairs; }
            } else {
                if (xt != wh_t && vtc == 0) ++blocked_singles;
                int eff_c = xc + (xt == wh_t ? 1 : 0);
                if (eff_c >= 2 && vtc >= 1) mb += P.match_w * 2;
                else mb += (vtc >= 2 ? P.match_w : (vtc == 1 ? P.match_w / 4 : 0));
            }
        }

        // Exact 0-step deadlock filter (nL == 6 with no visible matching pair)
        if (nL == 6 && !has_live_pair6) return false;

        // Exact 1-step airtight deadlock filter:
        // 5 distinct singletons in tray + 0 visible matches + no warehouse push -> next move forces 6 singletons (100% dead!)
        if (nL == 5 && !has_any_pair && !any_tray_vis && ns.wh_idx < 0 && !(use_wh && ns.banked >= 3)) {
            return false;
        }

        int64_t wh_bon = 0;
        if (use_wh) {
            if (ns.wh_idx < 0) wh_bon = (ns.banked >= 3) ? 26000LL : (static_cast<int64_t>(ns.banked) * 4000LL);
            else {
                int v_wh = vis_type_cnt(ns.vis, wh_t);
                wh_bon = (t_wh_cnt + v_wh >= 2) ? 14000LL : -4500LL;
            }
        }

        int64_t clog_pen = (blocked_singles >= 3) ? (static_cast<int64_t>(blocked_singles - 2) * (P.tray_pen / 3)) : 0LL;
        if (blocked_pairs >= 2 && nL >= 5 && !has_live_pair6) {
            clog_pen += static_cast<int64_t>(P.tray_pen);
        }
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
        return true;
    }

    // Hash-first probe: returns slot index >= 0 if BRAND NEW (caller writes nxt_buf[nxt_cnt]), or -1 if ALREADY SEEN!
    static inline int probe_new_slot(uint64_t h, int cur_gen, int ht_mask,
                                     const std::vector<uint64_t>& ht_key,
                                     const std::vector<int>& ht_gen) {
        int slot = static_cast<int>(h & static_cast<uint64_t>(ht_mask));
        while (ht_gen[slot] == cur_gen) {
            if (ht_key[slot] == h) return -1; // Duplicate!
            slot = (slot + 1) & ht_mask;
        }
        return slot;
    }

    WorkerResult run_beam(const Profile& P, const CandInput& start_in, int64_t wave_deadline_ms) {
        bool use_wh = P.use_own_wh && (allow_wh != 0);
        std::vector<int> exc_w(N);
        for (int i = 0; i < N; ++i) {
            if (depth_w[i] == 0) exc_w[i] = -P.leaf_pen;
            else exc_w[i] = tower_h[i] * P.hw + depth_w[i] * P.dww + b_layers[i] * P.layer_w + anc_cnt[i] * 35;
        }

        int max_beam_w = (P.beam_w * beam_mult_pct) / 100;
        if (max_beam_w < 220) max_beam_w = 220;
        if (max_beam_w > 4800) max_beam_w = 4800;
        int eff_beam_w = std::min(max_beam_w, 1400);

        int rem_total_levels = std::max(1, N - start_in.start_k);
        int max_nxt = std::max(32000, max_beam_w * 15);
        int ht_size = 65536;
        while (ht_size < max_nxt * 2) ht_size <<= 1;
        int ht_mask = ht_size - 1;

        int arena_cap = rem_total_levels * max_beam_w * (use_wh ? 2 : 1) + 65536;
        std::vector<MoveNode> arena;
        arena.reserve(std::min(arena_cap, 262144));
        arena.push_back(MoveNode{0, 0, -1});
        int arena_len = 1;

        int cur_cap = max_beam_w + 800;
        std::vector<SearchState> cur_buf(cur_cap);
        std::vector<SearchState> nxt_buf(max_nxt);
        std::vector<uint64_t> ht_key(ht_size, 0);
        std::vector<int> ht_gen(ht_size, 0);
        int cur_gen = 0;

        std::vector<std::vector<SearchState>> ht_jumps;
        if (allow_ht != 0) ht_jumps.resize(N + 1);

        std::vector<int> vis_list(N);
        std::vector<int> eg_cands(64 * 72);
        std::vector<int> eg_pris(64 * 72);
        FlatDfsTable eg_seen;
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

        double avg_us_per_state = 0.0;
        int64_t beam_sum = 0;
        int beam_levels = 0;
        int64_t start_ms = elapsed_ms();
        int64_t target_wave_ms = start_ms + static_cast<int64_t>((wave_deadline_ms - start_ms) * 0.90);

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

            if (k >= start_in.start_k + 4 && avg_us_per_state > 0.05) {
                int64_t rem_us = (target_wave_ms - elapsed_ms()) * 1000LL;
                int rem_levels = N - k;
                if (rem_us <= 30000LL) {
                    eff_beam_w = 220;
                } else {
                    double budget_us_per_lvl = static_cast<double>(rem_us) / static_cast<double>(rem_levels);
                    int paced_w = static_cast<int>(budget_us_per_lvl / avg_us_per_state);
                    if (paced_w < 220) paced_w = 220;
                    if (paced_w > max_beam_w) paced_w = max_beam_w;
                    if (paced_w < eff_beam_w) eff_beam_w = paced_w;
                    else if (paced_w > eff_beam_w) eff_beam_w = std::min(paced_w, eff_beam_w + 350);
                }
            }

            if (cur_cnt > eff_beam_w) {
                partition_diverse_top_k(cur_buf.data(), cur_cnt, eff_beam_w);
                cur_cnt = eff_beam_w;
            }

            // Deep Exact Endgame DFS with flat zero-alloc hash table (starts at N-62!)
            if (N >= 60 && (k == N - 62 || k == N - 50 || k == N - 38 || k == N - 28 || k == N - 18 || (k == start_in.start_k && N - k <= 62))
                && elapsed_ms() < wave_deadline_ms - 35) {
                int try_n = std::min(cur_cnt, 16);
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
                    int budget = 110000;
                    int end_l = 0;
                    eg_seen.reset();
                    std::vector<MoveNode> suf;
                    suf.reserve(72);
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

            int64_t lvl_t0_us = elapsed_us();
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

                    uint8_t n_diam = st.diam;
                    int16_t n_wh = st.wh_idx;
                    uint8_t n_bk = st.banked;
                    uint8_t cmd2 = 0;
                    int16_t val2 = -1;

                    if (matched) {
                        if (mt == 1) n_diam = static_cast<uint8_t>(n_diam + 1);
                        if (n_wh < 0 && n_bk < 3) n_bk = static_cast<uint8_t>(n_bk + 1);
                    }

                    if (n_wh >= 0) {
                        int cur_wh_t = b_types[n_wh];
                        int cnt_w = 0;
                        int t_len = tr_len(nt);
                        for (int ti = 0; ti < t_len; ++ti) if (b_types[tr_get(nt, ti)] == cur_wh_t) ++cnt_w;
                        if (cnt_w >= 2) {
                            nt = tr_remove_type(nt, cur_wh_t);
                            cmd2 = 153; val2 = n_wh;
                            if (cur_wh_t == 1) n_diam = static_cast<uint8_t>(n_diam + 1);
                            n_wh = -1;
                            n_bk = 0;
                        }
                    }

                    Bits5 nr = st.rem;
                    nr.set(mi);
                    int nc = k + 1;

                    // RARE HOT TIME BRANCH (only when 5 diamond triplets hit!)
                    if (allow_ht != 0 && n_diam >= 5) {
                        Bits5 nv = st.vis;
                        int dvis = apply_vis_after_rem(mi, nr, nv);
                        if (!nv.is_empty()) {
                            int avoid_t = (n_wh >= 0) ? b_types[n_wh] : -1;
                            bool has_vis_non1 = false;
                            for (int t = 2; t <= max_type; ++t) {
                                if (t != avoid_t && vis_type_cnt(nv, t) > 0) { has_vis_non1 = true; break; }
                            }
                            int base_pid = st.parent_node_id;
                            if (arena_len + max_type + 4 < arena_cap) {
                                int n1 = arena_len++;
                                arena.push_back(MoveNode{base_pid, 150, static_cast<int16_t>(mi)});
                                base_pid = n1;
                                if (cmd2 != 0) {
                                    int n2 = arena_len++;
                                    arena.push_back(MoveNode{base_pid, cmd2, val2});
                                    base_pid = n2;
                                }
                            } else {
                                base_pid = -1;
                            }
                            int base_ev = st.ev + exc_w[mi];
                            for (int ht_t = 1; ht_t <= max_type; ++ht_t) {
                                if (has_vis_non1 && (ht_t == 1 || ht_t == avoid_t)) continue;
                                if (vis_type_cnt(nv, ht_t) == 0) continue;

                                SearchState hs{};
                                hs.rem = nr;
                                hs.vis = nv;
                                hs.parent_node_id = st.parent_node_id;
                                hs.wh_idx = n_wh;
                                hs.banked = n_bk;
                                hs.cmd1 = 150; hs.val1 = static_cast<int16_t>(mi);
                                hs.cmd2 = cmd2; hs.val2 = val2;
                                int elim_ev = 0;
                                int elim_cnt = apply_hot_time(ht_t, hs.rem, hs.vis, exc_w.data(), elim_ev);
                                int hnc = nc + elim_cnt;
                                hs.ev = base_ev + elim_ev;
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
                        (void)dvis;
                    }

                    // FAST PATH: HASH-FIRST DEDUP BEFORE apply_vis_after_rem() AND BEFORE SCORING!
                    // Eliminates 70%-85% of duplicate vis updates, vis_type_cnt loops, and struct copies!
                    int nL = tr_len(nt);
                    int eff_l = nL + (n_wh >= 0 ? 1 : 0);

                    if (nc == N) {
                        if (nc > best_cleared || (nc == best_cleared && eff_l < best_eff_tray)) {
                            SearchState win_st = st;
                            win_st.rem = nr;
                            win_st.vis = Bits5{};
                            win_st.vis_cnt = 0;
                            win_st.tray_ids = nt;
                            win_st.wh_idx = n_wh;
                            win_st.banked = n_bk;
                            win_st.diam = n_diam;
                            win_st.ev = st.ev + exc_w[mi];
                            win_st.cmd1 = 150; win_st.val1 = static_cast<int16_t>(mi);
                            win_st.cmd2 = cmd2; win_st.val2 = val2;
                            win_st.ht_type = 0;
                            best_cleared = nc;
                            best_eff_tray = eff_l;
                            best_state = win_st;
                            has_eg_suffix = false;
                            if (nL <= 5 && n_wh < 0) {
                                global_solved.fetch_add(1, std::memory_order_relaxed);
                                goto DONE_BEAM;
                            }
                        }
                        continue;
                    }

                    uint64_t h = hash_state(nr, nt, n_wh, n_bk, n_diam);
                    int slot = probe_new_slot(h, cur_gen, ht_mask, ht_key, ht_gen);
                    bool need_wh_branch = (use_wh && n_wh < 0 && n_bk >= 3 && nL >= 5 && cmd2 == 0 && nc < N - 4);

                    if (slot < 0 && !need_wh_branch) {
                        // Already generated identical (rem, tray_sig, wh, banked, diam) in this level!
                        continue;
                    }

                    // Brand-new unique state (or WH push needed): compute vis update ONCE!
                    Bits5 nv = st.vis;
                    int16_t n_vis_cnt = static_cast<int16_t>(st.vis_cnt + apply_vis_after_rem(mi, nr, nv));
                    int32_t n_ev = st.ev + exc_w[mi];

                    if (nc > best_cleared || (nc == best_cleared && eff_l < best_eff_tray)) {
                        best_cleared = nc;
                        best_eff_tray = eff_l;
                        best_state = st;
                        best_state.rem = nr;
                        best_state.vis = nv;
                        best_state.vis_cnt = n_vis_cnt;
                        best_state.tray_ids = nt;
                        best_state.wh_idx = n_wh;
                        best_state.banked = n_bk;
                        best_state.diam = n_diam;
                        best_state.ev = n_ev;
                        best_state.cmd1 = 150; best_state.val1 = static_cast<int16_t>(mi);
                        best_state.cmd2 = cmd2; best_state.val2 = val2;
                        best_state.ht_type = 0;
                        has_eg_suffix = false;
                    }

                    if (slot >= 0 && n_vis_cnt > 0 && nxt_cnt < max_nxt) {
                        SearchState& dst = nxt_buf[nxt_cnt];
                        dst.ev = n_ev;
                        dst.parent_node_id = st.parent_node_id;
                        dst.vis_cnt = n_vis_cnt;
                        dst.wh_idx = n_wh;
                        dst.banked = n_bk;
                        dst.diam = n_diam;
                        dst.cmd1 = 150; dst.val1 = static_cast<int16_t>(mi);
                        dst.cmd2 = cmd2; dst.val2 = val2;
                        dst.ht_type = 0;
                        dst.rem = nr;
                        dst.vis = nv;
                        dst.tray_ids = nt;
                        if (score_if_alive(dst, P, use_wh)) {
                            ht_gen[slot] = cur_gen;
                            ht_key[slot] = h;
                            ++nxt_cnt;
                        }
                    }

                    if (need_wh_branch && n_vis_cnt > 0 && nxt_cnt < max_nxt) {
                        int p_cnt = pick_wh_push(nt, nv, wh_push_buf);
                        for (int pi = 0; pi < p_cnt && nxt_cnt < max_nxt; ++pi) {
                            int pid = wh_push_buf[pi];
                            uint64_t p_tr = tr_remove_id(nt, pid);
                            uint64_t ph = hash_state(nr, p_tr, static_cast<int16_t>(pid), 0, n_diam);
                            int pslot = probe_new_slot(ph, cur_gen, ht_mask, ht_key, ht_gen);
                            if (pslot < 0) continue;
                            SearchState& pdst = nxt_buf[nxt_cnt];
                            pdst.ev = n_ev;
                            pdst.parent_node_id = st.parent_node_id;
                            pdst.vis_cnt = n_vis_cnt;
                            pdst.wh_idx = static_cast<int16_t>(pid);
                            pdst.banked = 0;
                            pdst.diam = n_diam;
                            pdst.cmd1 = 150; pdst.val1 = static_cast<int16_t>(mi);
                            pdst.cmd2 = 16; pdst.val2 = static_cast<int16_t>(pid);
                            pdst.ht_type = 0;
                            pdst.rem = nr;
                            pdst.vis = nv;
                            pdst.tray_ids = p_tr;
                            if (score_if_alive(pdst, P, use_wh)) {
                                ht_gen[pslot] = cur_gen;
                                ht_key[pslot] = ph;
                                ++nxt_cnt;
                            }
                        }
                    }
                }
            }

            int64_t lvl_us = elapsed_us() - lvl_t0_us;
            if (cur_cnt >= 40 && lvl_us > 0) {
                double sample = static_cast<double>(lvl_us) / static_cast<double>(cur_cnt);
                avg_us_per_state = (avg_us_per_state == 0.0) ? sample : (avg_us_per_state * 0.70 + sample * 0.30);
            }

            int keep = nxt_cnt;
            if (keep > eff_beam_w) {
                partition_diverse_top_k(nxt_buf.data(), nxt_cnt, eff_beam_w);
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

        // Final-Frontier Exhaustive Backtrack Rescue (up to 68 tiles left, 220,000 flat-table DFS nodes!)
        if (N >= 60 && best_cleared < N && best_cleared >= N - 68 && global_solved.load(std::memory_order_relaxed) < global_stop_target && elapsed_ms() < wave_deadline_ms - 35) {
            int rem_k = best_state.rem.popcount();
            if (rem_k < N && N - rem_k <= 68) {
                int rescue_budget = 220000;
                int end_l = 0;
                eg_seen.reset();
                std::vector<MoveNode> suf;
                suf.reserve(72);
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
        wr.path = build_path(arena, best_state, has_eg_suffix ? &best_eg_suffix : nullptr,
                             start_in.prefix_path.empty() ? nullptr : &start_in.prefix_path);
        return wr;
    }

    // Replays best partial path to generate mid-game rollback checkpoints for LNS Wave 5 Rescue!
    std::vector<CandInput> extract_rollback_checkpoints(const std::vector<MoveNode>& path, int best_clr) const {
        std::vector<CandInput> snaps;
        Bits5 rem{};
        Bits5 vis = init_vis;
        uint64_t tr = 0ULL;
        int16_t wh = -1;
        uint8_t bk = 0;
        uint8_t diam = 0;
        std::vector<MoveNode> acc;
        acc.reserve(path.size());

        std::vector<CandInput> all_safe;
        for (const auto& m : path) {
            if (m.cmd == 150) {
                if (m.val < 0 || m.val >= N || rem.get(m.val)) break;
                uint64_t nt = 0;
                bool matched = false;
                if (!tr_add_or_match(tr, m.val, nt, matched)) break;
                tr = nt;
                apply_move(m.val, rem, vis);
                if (matched) {
                    if (b_types[m.val] == 1) ++diam;
                    if (wh < 0 && bk < 3) ++bk;
                }
                acc.push_back(m);
            } else if (m.cmd == 16) {
                if (wh >= 0 || bk < 3) break;
                tr = tr_remove_id(tr, m.val);
                wh = m.val;
                bk = 0;
                acc.push_back(m);
            } else if (m.cmd == 153) {
                if (wh != m.val || m.val < 0 || m.val >= N) break;
                int wt = b_types[m.val];
                tr = tr_remove_type(tr, wt);
                if (wt == 1) ++diam;
                wh = -1;
                bk = 0;
                acc.push_back(m);
            } else if (m.cmd == 21) {
                int dummy = 0;
                apply_hot_time(m.val, rem, vis, nullptr, dummy);
                tr = 0ULL;
                diam = 0;
                acc.push_back(m);
            }

            if (wh < 0 && tr_len(tr) <= 4) {
                CandInput ci;
                ci.start_k = rem.popcount();
                ci.start_rem = rem;
                ci.start_vis = vis;
                ci.start_tray_ids = tr;
                ci.start_wh_idx = wh;
                ci.start_banked = bk;
                ci.start_diam = diam;
                ci.prefix_path = acc;
                all_safe.push_back(std::move(ci));
            }
        }
        if (all_safe.empty()) return snaps;

        // Pick 6 distinct rollback depths before the stall point (deepest to earliest)
        int offsets[6] = {10, 22, 36, 54, 78, std::max(12, best_clr / 2)};
        std::vector<int> used_k;
        for (int oi = 0; oi < 6; ++oi) {
            int tgt = std::max(0, best_clr - offsets[oi]);
            int best_idx = -1;
            int best_dist = 999999;
            for (size_t i = 0; i < all_safe.size(); ++i) {
                int d = std::abs(all_safe[i].start_k - tgt);
                if (d < best_dist) { best_dist = d; best_idx = static_cast<int>(i); }
            }
            if (best_idx >= 0) {
                int sk = all_safe[best_idx].start_k;
                if (std::find(used_k.begin(), used_k.end(), sk) == used_k.end() && sk < N - 6) {
                    used_k.push_back(sk);
                    CandInput c = all_safe[best_idx];
                    c.cand_id = static_cast<int>(snaps.size());
                    snaps.push_back(std::move(c));
                }
            }
        }
        return snaps;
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
    ctx.cb_off.assign(ctx.N + 1, 0);
    ctx.cb_flat.reserve(ctx.N * 4);
    for (int i = 0; i < ctx.N; ++i) {
        ctx.cb_off[i] = static_cast<int>(ctx.cb_flat.size());
        for (int j = 0; j < ctx.N; ++j) {
            if (i != j && ctx.b_layers[i] > ctx.b_layers[j]) {
                if (std::abs(ctx.b_rows[i] - ctx.b_rows[j]) < tile_h && std::abs(ctx.b_cols[i] - ctx.b_cols[j]) < tile_w) {
                    ctx.covers[j].set(i);
                    ctx.covered_by[i].set(j);
                    ctx.cb_flat.push_back(j);
                }
            }
        }
    }
    ctx.cb_off[ctx.N] = static_cast<int>(ctx.cb_flat.size());

    ctx.init_vis = Bits5{};
    for (int i = 0; i < ctx.N; ++i) if (ctx.covers[i].is_empty()) ctx.init_vis.set(i);
    ctx.init_vis_cnt = ctx.init_vis.popcount();

    std::vector<int> ord(ctx.N);
    for (int i = 0; i < ctx.N; ++i) ord[i] = i;
    std::sort(ord.begin(), ord.end(), [&](int a, int b) { return ctx.b_layers[a] < ctx.b_layers[b]; });

    std::vector<Bits5> desc_mask(ctx.N);
    ctx.tower_h.assign(ctx.N, 0);
    ctx.depth_w.assign(ctx.N, 0);
    ctx.anc_cnt.assign(ctx.N, 0);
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
    for (int i = 0; i < ctx.N; ++i) {
        const Bits5& dm = desc_mask[i];
        uint64_t d0 = dm.w0; while (d0) { int b = ctz64(d0); d0 &= d0 - 1ULL; ctx.anc_cnt[b]++; }
        uint64_t d1 = dm.w1; while (d1) { int b = ctz64(d1); d1 &= d1 - 1ULL; ctx.anc_cnt[64 + b]++; }
        uint64_t d2 = dm.w2; while (d2) { int b = ctz64(d2); d2 &= d2 - 1ULL; ctx.anc_cnt[128 + b]++; }
        uint64_t d3 = dm.w3; while (d3) { int b = ctz64(d3); d3 &= d3 - 1ULL; ctx.anc_cnt[192 + b]++; }
        uint64_t d4 = dm.w4; while (d4) { int b = ctz64(d4); d4 &= d4 - 1ULL; ctx.anc_cnt[256 + b]++; }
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
            wave1.push_back({2600, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, 0U, 11U, true,  "W1-WH-FreeVis"});
            wave1.push_back({2600, 1500,  80,  7000, 16000, 4500, 10000, 200, 16000, 0U, 22U, true,  "W1-WH-MaxOpen"});
            wave1.push_back({2600,  800, 200,  9000, 26000, 2600, 18000,   0, 16000, 0U, 33U, true,  "W1-WH-DWBank"});
            wave1.push_back({2600,  300, 260, 12000, 28000, 2400, 20000,   0, 16000, 0U, 44U, true,  "W1-WH-DeepCore"});
            wave1.push_back({2600, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, 0U, 55U, false, "W1-Pure-FreeVis"});
            wave1.push_back({2600, 1300, 110,  8000, 22000, 3200, 15000, 300, 28000, 0U, 66U, true,  "W1-WH-TopLayer"});
        } else {
            // Ultra-Wide Hash-First Wave 1 (3000 beam cap!)
            wave1.push_back({3000, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, 0U, 11U, false, "W1-FreeVis"});
            wave1.push_back({3000, 1500,  80,  7000, 16000, 4500, 10000, 200, 16000, 0U, 22U, false, "W1-MaxOpen"});
            wave1.push_back({3000,  800, 200,  9000, 26000, 2600, 18000,   0, 16000, 0U, 33U, false, "W1-DWBank"});
            wave1.push_back({3000,  500, 180,  5000, 32000, 2200, 22000,   0, 16000, 0U, 44U, false, "W1-CleanTray"});
            wave1.push_back({3000,  300, 260, 12000, 28000, 2400, 20000,   0, 16000, 0U, 55U, false, "W1-DeepCore"});
            wave1.push_back({3000, 1300, 110,  8000, 22000, 3200, 15000, 300, 28000, 0U, 66U, false, "W1-TopDiam"});
        }

        int w1_pct = (ctx.wave_count >= 4) ? 34 : (ctx.wave_count >= 3 ? 42 : 62);
        int64_t w1_deadline = (ctx.N < 40 || ctx.wave_count <= 1)
            ? static_cast<int64_t>(ctx.timeout_ms)
            : static_cast<int64_t>((ctx.timeout_ms * w1_pct) / 100);

        std::vector<WorkerResult> res1(wave1.size());
        ctx.parallel_for(static_cast<int>(wave1.size()), [&](int pi) {
            res1[pi] = ctx.run_beam(wave1[pi], root_in, w1_deadline);
        });
        WorkerResult best = res1[0];
        for (size_t i = 1; i < res1.size(); ++i) best = ctx.pick_best(best, res1[i]);

        if (ctx.N >= 40 && ctx.wave_count >= 2 && ctx.global_solved.load() == 0 && ctx.elapsed_ms() < ctx.timeout_ms - 500) {
            int w2_pct = (ctx.wave_count >= 4) ? 60 : (ctx.wave_count >= 3 ? 72 : 100);
            int64_t w2_deadline = static_cast<int64_t>((ctx.timeout_ms * w2_pct) / 100);
            bool wh = (ctx.allow_wh != 0);
            int bw = wh ? 2400 : 2800;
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
            int bw3 = wh ? 2300 : 2600;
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

        // WAVE 4: 2-ROUND ITERATIVE LNS CHECKPOINT ROLLBACK RESCUE (branches directly from mid-game safe checkpoints!)
        if (ctx.N >= 40 && ctx.wave_count >= 4 && ctx.global_solved.load() == 0 && ctx.elapsed_ms() < ctx.timeout_ms - 300) {
            bool wh = (ctx.allow_wh != 0);
            int bw4 = wh ? 2600 : 3400;
            int64_t rem_w4 = static_cast<int64_t>(ctx.timeout_ms) - ctx.elapsed_ms();
            int64_t w4a_deadline = (rem_w4 > 1400)
                ? (ctx.elapsed_ms() + (rem_w4 * 58) / 100)
                : static_cast<int64_t>(ctx.timeout_ms);

            auto snapsA = ctx.extract_rollback_checkpoints(best.path, best.cleared);
            std::vector<Profile> rescue_profsA = {
                {bw4,  150, 340, 18000, 26000, 3200, 18000,   0, 24000, 32767U, 1313U, wh, "W4-LNS-HyperDeep"},
                {bw4,  850, 170,  4000, 48000, 2000, 38000,   0, 18000, 16383U, 1414U, wh, "W4-LNS-TrayGuard"},
                {bw4, 1250, 130,  9000, 20000, 4400, 15000, 250, 55000, 32767U, 1515U, wh, "W4-LNS-DiamondBurst"},
                {bw4, 1700, 110, 28000, 30000, 4600, 22000, 300, 22000, 32767U, 1616U, wh, "W4-LNS-AntiDeadlock"},
                {bw4, 1000, 180,  7500, 24000, 3600, 16000, 120, 26000, 65535U, 1717U, wh, "W4-LNS-BalancedJit"},
                {bw4,  500, 240, 10000, 22000, 4200, 14000, 450, 36000, 65535U, 1818U, wh, "W4-LNS-ChaosRescue"}
            };

            std::vector<WorkerResult> res4a(rescue_profsA.size());
            ctx.parallel_for(static_cast<int>(rescue_profsA.size()), [&](int pi) {
                const CandInput& start_cand = (pi < static_cast<int>(snapsA.size())) ? snapsA[pi] : root_in;
                res4a[pi] = ctx.run_beam(rescue_profsA[pi], start_cand, w4a_deadline);
            });
            for (const auto& r : res4a) best = ctx.pick_best(best, r);

            // Round 4B: Fresh iterative rollback from updated frontier if still partial & time remains!
            if (ctx.global_solved.load() == 0 && ctx.elapsed_ms() < ctx.timeout_ms - 320) {
                auto snapsB = ctx.extract_rollback_checkpoints(best.path, best.cleared);
                int bw4b = wh ? 2800 : 3800;
                std::vector<Profile> rescue_profsB = {
                    {bw4b,  600, 220, 14000, 34000, 3400, 24000, 100, 28000, 65535U, 2121U, wh, "W4B-LNS-DeepPush"},
                    {bw4b, 1400, 140, 24000, 26000, 4800, 18000, 250, 20000, 65535U, 2222U, wh, "W4B-LNS-MaxOpen"},
                    {bw4b,  300, 320, 16000, 42000, 2400, 32000,   0, 22000, 32767U, 2323U, wh, "W4B-LNS-CleanCore"},
                    {bw4b, 1100, 160,  8000, 22000, 4000, 16000, 350, 48000, 65535U, 2424U, wh, "W4B-LNS-Chaos2"}
                };
                std::vector<WorkerResult> res4b(rescue_profsB.size());
                ctx.parallel_for(static_cast<int>(rescue_profsB.size()), [&](int pi) {
                    const CandInput& start_cand = (pi < static_cast<int>(snapsB.size())) ? snapsB[pi] : root_in;
                    res4b[pi] = ctx.run_beam(rescue_profsB[pi], start_cand, static_cast<int64_t>(ctx.timeout_ms));
                });
                for (const auto& r : res4b) best = ctx.pick_best(best, r);
            }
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
            {1800, 1100, 120,  6000, 20000, 3800, 12000,   0, 16000, j_mask, 111U, true,  "Coop-WH-FreeVis"},
            {1800, 1500,  80,  7000, 16000, 4500, 10000, 200, 16000, j_mask, 222U, false, "Coop-Clean-MaxOpen"},
            {1800,  800, 200,  9000, 26000, 2600, 18000,   0, 16000, j_mask, 333U, true,  "Coop-WH-DWBank"},
            {1800,  500, 180,  5000, 32000, 2200, 22000,   0, 16000, j_mask, 444U, false, "Coop-Clean-Tray"},
            {1800,  300, 260, 12000, 28000, 2400, 20000,   0, 16000, j_mask, 555U, true,  "Coop-WH-DeepCore"},
            {1800, 1300, 110,  8000, 22000, 3200, 15000, 300, 16000, j_mask, 666U, true,  "Coop-WH-TopLayer"}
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
