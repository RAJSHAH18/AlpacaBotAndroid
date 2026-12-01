#pragma once
#include <string>

namespace alpaca {

// Executes the native Zero-GC bitmask beam + Own-WH + Hot-Time + Endgame DFS solver.
// Input format (whitespace-delimited text):
//   Header: <mode> <N> <allowHT> <allowWH> <timeoutMs> <beamMultPct> <waveCount> <maxThreads>
//   Followed by N lines: <layer> <row> <col> <type>
//   If mode == 1 (Co-op continuation batch):
//     <numCands>
//     For each candidate: <candId> <remCnt> <trLen> <diam> <banked> [remIndices...] [trayIndices...]
//
// Output format:
//   Mode 0:
//     RESULT <cleared> <N> <effTrayLen> <profileName> <elapsedMs> <tileH>x<tileW> <avgBeam>
//     <cmd> <val> [htFallbackTypes...]
//   Mode 1:
//     BATCH <numCands> <elapsedMs> <tileH>x<tileW>
//     CAND <candId> <cleared> <effTrayLen> <pathLen>
//     <cmd> <val> ...
std::string solve_from_text(const std::string& input);

} // namespace alpaca
