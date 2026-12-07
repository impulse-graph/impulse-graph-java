package org.impulsegraph.builder;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.builder.api.*;
import org.impulsegraph.builder.spi.AttributeChunkIterator;
import org.impulsegraph.builder.spi.AttributeDataSource;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("DECIMAL64 DataType & StreamingSnapshotWriter Tests")
class Decimal64BuilderTest {

	@Test
	@DisplayName("DataType.decimal64 validates precision and scale bounds")
	void testDataTypeDecimal64Validation() {
		DataType d1 = DataType.decimal64(10, 2);
		assertThat(d1.baseCode()).isEqualTo((byte) 0x15);
		assertThat(d1.typeCode(Nullability.NON_NULL)).isEqualTo((byte) 0x15);
		assertThat(d1.typeCode(Nullability.NULLABLE)).isEqualTo((byte) 0x95);
		assertThat(d1.elementSize()).isEqualTo(8);
		assertThat(d1.dimension()).isEqualTo(1);
		assertThat(d1.precision()).isEqualTo(10);
		assertThat(d1.scale()).isEqualTo(2);
		assertThat(d1.name()).isEqualTo("DECIMAL64(10,2)");

		// Boundary values
		assertThat(DataType.decimal64(1, 0).precision()).isEqualTo(1);
		assertThat(DataType.decimal64(1, 1).scale()).isEqualTo(1);
		assertThat(DataType.decimal64(18, 0).precision()).isEqualTo(18);
		assertThat(DataType.decimal64(18, 18).scale()).isEqualTo(18);

		// Invalid precision/scale
		assertThatThrownBy(() -> DataType.decimal64(0, 0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DataType.decimal64(19, 2)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DataType.decimal64(5, -1)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DataType.decimal64(5, 6)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("StreamingSnapshotWriter roundtrips non-nullable and nullable DECIMAL64(10, 2) attributes")
	void testStreamingWriterDecimal64Roundtrip(@TempDir Path tempDir) throws Exception {
		long[] prices = {1999L, 4500L, -100L, 0L};
		long[] discounts = {50L, 0L, 250L, 1000L};
		boolean[] discountValid = {true, false, true, true};

		DomainDefinition itemDomain = DomainDefinition.builder(4L).idWidth(PrimitiveWidth.UINT32)
				.addAttribute("price", decimal64Source(10, 2, Nullability.NON_NULL, prices, null))
				.addAttribute("discount", decimal64Source(10, 2, Nullability.NULLABLE, discounts, discountValid))
				.build();

		RelationDefinition related = RelationDefinition.builder("Item", "Item")
				.addTopology(Topology.CSR, CompressionScheme.RAW)
				.dataSource(new SimpleEdgeSource(List.of(new SimpleEdgeSource.Edge(0, 1)))).build();

		Path out = tempDir.resolve("decimal64_streaming.imps");
		SnapshotBuilder.create().withVersion((short) 11).withStagingDirectory(tempDir.resolve("stage"))
				.addDomain("Item", itemDomain).addRelation("RELATED", related).writeTo(out);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(out, arena, true);
			BinarySnapshotLoader.LoadedDomain dom = loaded.getDomain("Item");
			assertThat(dom).isNotNull();

			BinarySnapshotLoader.LoadedAttribute priceAttr = dom.getAttribute("price");
			assertThat(priceAttr.typeCode()).isEqualTo((byte) 0x15);
			assertThat(priceAttr.isNullable()).isFalse();
			assertThat(priceAttr.precision()).isEqualTo(10);
			assertThat(priceAttr.scale()).isEqualTo(2);
			assertThat(priceAttr.dataOffset() & 127L).isZero();

			BinarySnapshotLoader.LoadedAttribute discAttr = dom.getAttribute("discount");
			assertThat(discAttr.typeCode()).isEqualTo((byte) 0x15);
			assertThat(discAttr.isNullable()).isTrue();
			assertThat(discAttr.precision()).isEqualTo(10);
			assertThat(discAttr.scale()).isEqualTo(2);
			assertThat(discAttr.validityOffset() & 127L).isZero();
			assertThat(discAttr.dataOffset() & 127L).isZero();

			OffHeapSlice priceSeg = dom.getAttributeSegment("price");
			OffHeapSlice discSeg = dom.getAttributeSegment("discount");
			OffHeapSlice discVal = dom.getValiditySegment("discount");
			for (int i = 0; i < prices.length; i++) {
				assertThat(priceSeg.getLongAtIndexLE(i)).isEqualTo(prices[i]);
				assertThat(discSeg.getLongAtIndexLE(i)).isEqualTo(discounts[i]);
				boolean isValid = ((discVal.getByte(i / 8) >>> (i % 8)) & 1) != 0;
				assertThat(isValid).isEqualTo(discountValid[i]);
			}
		}
	}

	private static AttributeDataSource decimal64Source(int precision, int scale, Nullability nullability, long[] values,
			boolean[] valid) {
		DataType dt = DataType.decimal64(precision, scale);
		return new AttributeDataSource() {
			@Override
			public DataType dataType() {
				return dt;
			}

			@Override
			public Nullability nullability() {
				return nullability;
			}

			@Override
			public AttributeChunkIterator iterator() {
				return new AttributeChunkIterator() {
					private int idx = 0;

					@Override
					public boolean hasNext() {
						return idx < values.length;
					}

					@Override
					public int nextChunk(OffHeapSlice destination, int limit) {
						int count = 0;
						while (idx < values.length && count < limit) {
							destination.setLongAtIndexLE(count, values[idx++]);
							count++;
						}
						return count;
					}

					@Override
					public int nextChunk(OffHeapSlice destination, boolean[] validityBits, int limit) {
						int count = 0;
						while (idx < values.length && count < limit) {
							validityBits[count] = valid[idx];
							destination.setLongAtIndexLE(count, values[idx]);
							idx++;
							count++;
						}
						return count;
					}
				};
			}
		};
	}
}
