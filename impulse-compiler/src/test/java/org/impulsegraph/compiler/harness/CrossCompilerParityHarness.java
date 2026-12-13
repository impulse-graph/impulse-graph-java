package org.impulsegraph.compiler.harness;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;

public class CrossCompilerParityHarness {

	private static OffHeapSlice allocInts(OffHeapArena arena, int... vals) {
		OffHeapSlice seg = arena.allocate((long) vals.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < vals.length; i++) {
			seg.setIntAtIndexLE(i, vals[i]);
		}
		return seg;
	}

	private static GraphSnapshot buildRebacSnapshot(OffHeapArena arena) {
		RelationSnapshot rMember = new RelationSnapshot(arena, 2, 1, allocInts(arena, 0, 1, 1), allocInts(arena, 0));
		rMember.setCatalogMetadata(0, 0, 1, (byte) 1, 0L, null);
		RelationSnapshot rGroup = new RelationSnapshot(arena, 3, 2, allocInts(arena, 0, 1, 2, 2),
				allocInts(arena, 1, 2));
		rGroup.setCatalogMetadata(1, 1, 1, (byte) 1, 0L, null);
		RelationSnapshot rAccess = new RelationSnapshot(arena, 3, 1, allocInts(arena, 0, 0, 0, 1), allocInts(arena, 1));
		rAccess.setCatalogMetadata(2, 1, 2, (byte) 1, 0L, null);
		Map<String, BinarySnapshotLoader.LoadedDomain> doms = Map.of("User",
				new BinarySnapshotLoader.LoadedDomain(0, "User", (byte) 0, 2L), "Group",
				new BinarySnapshotLoader.LoadedDomain(1, "Group", (byte) 0, 3L), "Resource",
				new BinarySnapshotLoader.LoadedDomain(2, "Resource", (byte) 0, 2L));
		return new GraphSnapshot(arena, Map.of("MEMBER_OF", rMember, "GROUP_INCLUDES", rGroup, "CAN_ACCESS", rAccess),
				Map.of(), Map.of(), doms);
	}

	private static GraphSnapshot buildChainSnapshot(OffHeapArena arena) {
		RelationSnapshot rel = new RelationSnapshot(arena, 5, 4, allocInts(arena, 0, 1, 2, 3, 4, 4),
				allocInts(arena, 1, 2, 3, 4));
		rel.setCatalogMetadata(0, 0, 0, (byte) 1, 0L, null);
		Map<String, BinarySnapshotLoader.LoadedDomain> doms = Map.of("Node",
				new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, 5L));
		return new GraphSnapshot(arena, Map.of("NEXT", rel), Map.of(), Map.of(), doms);
	}

	private static void runImpscm(String[] args) {
		// args: --v11-impscm <path> <opt:0|1> <snap:rebac|chain> [param0_u64
		// [param1_u64]]
		String path = args[1];
		boolean opt = !"0".equals(args[2]);
		String snapKind = args[3];
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			String src = Files.readString(Path.of(path));
			GraphSnapshot snap = "rebac".equals(snapKind) ? buildRebacSnapshot(arena) : buildChainSnapshot(arena);
			ImpScmCompiler.CompileResult cr;
			try {
				cr = ImpScmCompiler.compile(src, snap, opt);
			} catch (IllegalArgumentException ex) {
				String msg = ex.getMessage() != null ? ex.getMessage().replace("\"", "'") : "error";
				System.out.println("{\"status\": \"compile_error\", \"error\": \"" + msg + "\"}");
				return;
			}
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			int[] domCards = new int[view.domainCards.length];
			for (int i = 0; i < domCards.length; i++) {
				domCards[i] = (int) view.domainCards[i];
			}
			ImpulseInterpreter.SnapshotBinding binding = new ImpulseInterpreter.SnapshotBinding(domCards, view);
			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			for (int p = 4; p < args.length; p++) {
				ws.params.put(p - 4,
						new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_U64, true, Long.parseLong(args[p])));
			}
			ImpulseInterpreter.execute(cr.codeWords(), binding, ws);
			StringBuilder outJson = new StringBuilder("[");
			for (int s = 0; s < cr.outputNames().size(); s++) {
				if (s > 0) {
					outJson.append(",");
				}
				ImpulseVector v = ws.outputs.get(s);
				outJson.append("[");
				if (v != null && v.elemTag == ImpulseVector.TAG_F64 && v.f64Data != null) {
					for (int k = 0; k < v.length; k++) {
						if (k > 0) {
							outJson.append(",");
						}
						if (!v.isValidAt(k) || Double.isNaN(v.f64Data[k])) {
							outJson.append("null");
						} else {
							outJson.append(v.f64Data[k]);
						}
					}
				} else if (v != null && v.i64Data != null) {
					for (int k = 0; k < v.length; k++) {
						if (k > 0) {
							outJson.append(",");
						}
						if (!v.isValidAt(k)) {
							outJson.append("null");
						} else {
							outJson.append(v.i64Data[k]);
						}
					}
				}
				outJson.append("]");
			}
			outJson.append("]");
			String hex = HexFormat.of().formatHex(cr.impbBytes());
			System.out.println("{\"status\": \"ok\", \"vm_status\": " + ws.status + ", \"impb_hex\": \"" + hex
					+ "\", \"outputs\": " + outJson + "}");
		} catch (Exception e) {
			String msg = e.getMessage() != null ? e.getMessage().replace("\"", "'") : e.toString();
			System.out.println("{\"status\": \"error\", \"error\": \"" + msg + "\"}");
			System.exit(1);
		}
	}

	public static void main(String[] args) {
		if (args.length >= 4 && "--v11-impscm".equals(args[0])) {
			runImpscm(args);
			return;
		}
		System.err.println(
				"{\"status\": \"error\", \"error\": \"Usage: java CrossCompilerParityHarness --v11-impscm <path> <opt:0|1> <snap:rebac|chain> [param...]\"}");
		System.exit(1);
	}
}
