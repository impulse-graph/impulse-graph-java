package org.impulsegraph.compiler.disasm;

import org.impulsegraph.api.spi.ImpulseQueryCompiler;
import org.impulsegraph.compiler.emitter.ProgramBuilder;
import org.impulsegraph.compiler.spi.DefaultImpulseQueryCompiler;
import org.impulsegraph.vm.ImpulseImpbContainer;
import org.impulsegraph.vm.ImpulseIsaTables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ImpAsmDisassembler and DefaultImpulseQueryCompiler SPI Tests")
class ImpAsmDisassemblerTest {

	@Test
	@DisplayName("Disassembles long[] words including standard opcodes, 128-bit EXT_PAYLOAD, and unknown opcodes")
	void testDisassembleWordsAndExtendedPayload() {
		ProgramBuilder b = new ProgramBuilder();
		b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_FRONTIER, 0, 0, 0, 0, 0, 0, 0);
		b.emitLoadConstI64(1, 0x0123456789ABCDEFL);
		b.emitU16(ImpulseIsaTables.OP_WALK, ImpulseIsaTables.SUBOP_WALK_FWD, 0, 1, 0, 0, 0, 2, 0);
		b.emitU16(ImpulseIsaTables.OP_WALK, ImpulseIsaTables.SUBOP_WALK_REV, 0, 2, 1, 0, 0, 3, 0);
		b.emitU16(ImpulseIsaTables.OP_COLLECT, ImpulseIsaTables.SUBOP_COLLECT_FRONTIER_BITSET, 0, 0, 2, 0, 0, 0, 0);
		b.emit(0xFE, 0, 0, 0, 0, 0, 0, 0);
		b.emit(ImpulseIsaTables.OP_HALT, ImpulseIsaTables.SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		long[] words = b.toWordArray();
		String asm = ImpAsmDisassembler.disassemble(words);

		assertThat(asm).contains("IMPULSE VM BYTECODE DISASSEMBLY (.impas)");
		assertThat(asm).contains(".version 0.11.0");
		assertThat(asm).contains(".instructions " + words.length);
		assertThat(asm).contains("OP_LOAD_PARAM");
		assertThat(asm).contains("OP_LOAD_CONST");
		assertThat(asm).contains("EXT_PAYLOAD");
		assertThat(asm).contains("ext64=0x01234567000000FF");
		assertThat(asm).contains("OP_WALK");
		assertThat(asm).contains("OP_COLLECT");
		assertThat(asm).contains("OP_0xFE");
		assertThat(asm).contains("OP_HALT");
	}

	@Test
	@DisplayName("Disassembles encoded .impb container bytes via ImpAsmDisassembler and DefaultImpulseQueryCompiler SPI")
	void testDisassembleImpbBytesAndSpi() {
		ProgramBuilder b = new ProgramBuilder();
		b.emitLoadConstI64(0, 42L);
		b.emitU16(ImpulseIsaTables.OP_COLLECT, ImpulseIsaTables.SUBOP_COLLECT_SCALAR, 0, 0, 0, 0, 0, 0, 0);
		b.emit(ImpulseIsaTables.OP_HALT, ImpulseIsaTables.SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		ImpulseImpbContainer container = b.buildImpb(0, 0, 0);
		byte[] impbBytes = container.rawBytes;

		String fromDirect = ImpAsmDisassembler.disassemble(impbBytes);
		ImpulseQueryCompiler spi = new DefaultImpulseQueryCompiler();
		String fromSpi = spi.disassemble(impbBytes);

		assertThat(fromSpi).isEqualTo(fromDirect);
		assertThat(fromSpi).contains(".version 0.11.0");
		assertThat(fromSpi).contains("OP_LOAD_CONST");
		assertThat(fromSpi).contains("OP_COLLECT");
		assertThat(fromSpi).contains("OP_HALT");
	}

	@Test
	@DisplayName("DefaultImpulseQueryCompiler.lowerCelExpr lowers node, node-col, and edge modes and normalizes @param -> $param")
	void testLowerCelExprModesAndParamNormalization() {
		DefaultImpulseQueryCompiler spi = new DefaultImpulseQueryCompiler();

		// node mode: bare ident, node.x, cursor.x, and @param -> $param
		assertThat(spi.lowerCelExpr("age > 21", "node", "u")).isEqualTo("(> (attr u \"age\") 21)");
		assertThat(spi.lowerCelExpr("node.vm < @minVoltage || node.vm > @maxVoltage", "node", "b"))
				.isEqualTo("(or (< (attr b \"vm\") $minVoltage) (> (attr b \"vm\") $maxVoltage))");
		assertThat(spi.lowerCelExpr("b.score >= $cutoff && !b.inactive", "node", "b"))
				.isEqualTo("(and (>= (attr b \"score\") $cutoff) (not (attr b \"inactive\")))");

		// node-col mode: bare ident and node.x -> (load-node-attr "Dom" "attr")
		assertThat(spi.lowerCelExpr("voltage", "node-col", "Bus")).isEqualTo("(load-node-attr \"Bus\" \"voltage\")");
		assertThat(spi.lowerCelExpr("node.price * 2.0", "node-col", "Item"))
				.isEqualTo("(* (load-node-attr \"Item\" \"price\") 2.0)");

		// edge mode: bare ident, edge.x, src.x, tgt.x, @param -> $param
		assertThat(spi.lowerCelExpr("status == 1 && edge.mva_flow > @maxRating", "edge", ""))
				.isEqualTo("(and (= (edge-attr edge \"status\") 1) (> (edge-attr edge \"mva_flow\") $maxRating))");
		assertThat(spi.lowerCelExpr("src.voltage > tgt.voltage && edge.weight >= 0.5", "edge", null)).isEqualTo(
				"(and (> (attr src \"voltage\") (attr tgt \"voltage\")) (>= (edge-attr edge \"weight\") 0.5))");

		// String literals containing '@' must NOT be rewritten
		assertThat(spi.lowerCelExpr("email == \"user@example.com\"", "node", "u"))
				.isEqualTo("(= (attr u \"email\") \"user@example.com\")");

		// Error guards
		assertThatThrownBy(() -> spi.lowerCelExpr("edge.w > 1", "node", "u"))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> spi.lowerCelExpr("x > 1", "node-col", ""))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> spi.lowerCelExpr("bogus.x > 1", "edge", ""))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> spi.lowerCelExpr("x > 1", "unknown-mode", "u"))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
