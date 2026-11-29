// Fused trace: one raygen that runs pass A and the path loop for the same pixel.
//
// The two-pass build dispatches primary.rgen (camera ray, guides, one resumable continuation per pixel)
// and then indirect.rgen (the bounce loop over those continuations), with a host barrier and three
// reservoir/spp clears between them. This build keeps both bodies but calls them in sequence, so the
// continuation records and the guides pass A writes are read back by the same invocation that wrote
// them: the dispatch pair, its execution barrier, the continuation queue round trip and one of the two
// full-screen dispatches disappear from the frame.
//
// The fused form owns every per-pixel output of both dispatches, so it is dispatched instead of them,
// never in addition. It is only valid while nothing reads another pixel's pass A output inside the same
// dispatch: the reservoir history merge reads the previous frame's images and the guides of a
// reprojected texel, which pass A has already overwritten by the time pass B runs in the two-pass order.
// The host therefore keeps the fused raygen off a frame that has temporal reuse or indirect subsampling
// on (see RtComposite), and the two-pass pipeline stays the fallback for those frames.
//
// Everything the two bodies need comes from their own imports; the shared modules are imported once
// because both files import the same set, and each file's raygen entry point is compiled out by
// CAUSTICA_MONOLITHIC_TRACE so this file can define the only one.
#define CAUSTICA_MONOLITHIC_TRACE 1
#include "primary.rgen.slang"
#include "indirect.rgen.slang"

[shader("raygeneration")]
void main() {
    tracePrimaryPixel();
    // The path loop below re-reads the continuation records this invocation just wrote through a
    // different pointer (device queue write in pass A, const read in pass B). The barrier is the
    // device-scope ordering the host's dispatch barrier used to provide; without it the read may be
    // hoisted above the write.
    AllMemoryBarrier();
    traceIndirectPixel();
}
