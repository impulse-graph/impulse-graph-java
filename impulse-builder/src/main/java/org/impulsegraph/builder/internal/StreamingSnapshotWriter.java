package org.impulsegraph.builder.internal;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.builder.api.*;
import org.impulsegraph.builder.spi.AttributeChunkIterator;
import org.impulsegraph.builder.spi.AttributeDataSource;
import org.impulsegraph.builder.spi.EdgeChunkIterator;
import org.impulsegraph.builder.spi.RelationDataSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.*;

import static org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11.SECTION_FEAT_RAW_UINT16;
import static org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11.SECTION_FEAT_RAW_UINT32;
import static org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11.SPEC_MAGIC;
import static org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11.SPEC_VERSION_PACKED;

/**
 * Core streaming writer implementation for Impulse Binary Snapshots (v0.9.0,
 * v0.10.0, and v0.11.0; defaults to v0.11.0).
 */
public final class StreamingSnapshotWriter implements SnapshotBuilder {

	public static final String FOOTER_SHA256_KEY = "impulse.sha256";

	private Path stagingDirectory;
	private long stagingMemoryLimit = 64 * 1024 * 1024L; // 64 MB default
	private PrivateKey privateKey;
	private short specVersion = SPEC_VERSION_PACKED; // 11 (v0.11.0)

	private final Map<String, DomainDefinition> domains = new LinkedHashMap<>();
	private final Map<String, RelationDefinition> relations = new LinkedHashMap<>();
	private final Map<String, String> stringMetadata = new LinkedHashMap<>();
	private final Map<String, byte[]> binaryMetadata = new LinkedHashMap<>();

	public StreamingSnapshotWriter() {
	}

	/**
	 * Selects the CSR/CSC row-offset integer byte width (4 or 8). Switches to
	 * 64-bit offsets whenever source/target cardinality or edge count exceeds
	 * {@link Integer#MAX_VALUE}.
	 */
	static int selectEdgeIndexWidth(long srcNodeCount, long tgtNodeCount, long edgeCount) {
		return (srcNodeCount > Integer.MAX_VALUE || tgtNodeCount > Integer.MAX_VALUE || edgeCount > Integer.MAX_VALUE)
				? 8
				: 4;
	}

	/**
	 * Computes the spec-compliant {@code section_features} bitmask for a raw
	 * physical relation per {@code v0.11.0.yaml} and
	 * {@code FORMAT_SPECIFICATION.md §6.3}.
	 */
	static long computeSectionFeatures(short specVersion, int tgtIdWidth) {
		if (tgtIdWidth == 4) {
			return SECTION_FEAT_RAW_UINT32;
		}
		if (specVersion == 9 && tgtIdWidth == 2) {
			return SECTION_FEAT_RAW_UINT16;
		}
		return 0L;
	}

	@Override
	public SnapshotBuilder withVersion(short version) {
		if (version != 9 && version != 10 && version != 11) {
			throw new IllegalArgumentException("Unsupported snapshot version: " + version);
		}
		this.specVersion = version;
		return this;
	}

	@Override
	public SnapshotBuilder withStagingDirectory(Path tempDir) {
		this.stagingDirectory = tempDir;
		return this;
	}

	@Override
	public SnapshotBuilder withStagingMemoryLimit(long bytes) {
		this.stagingMemoryLimit = bytes;
		return this;
	}

	@Override
	public SnapshotBuilder withSignature(PrivateKey privateKey, List<Certificate> certChain) {
		this.privateKey = Objects.requireNonNull(privateKey, "privateKey cannot be null");
		return this;
	}

	@Override
	public SnapshotBuilder addDomain(String domainName, DomainDefinition domain) {
		Objects.requireNonNull(domainName, "domainName cannot be null");
		Objects.requireNonNull(domain, "domain cannot be null");
		domains.put(domainName, domain);
		return this;
	}

	@Override
	public SnapshotBuilder addRelation(String relationName, RelationDefinition relation) {
		Objects.requireNonNull(relationName, "relationName cannot be null");
		Objects.requireNonNull(relation, "relation cannot be null");
		relations.put(relationName, relation);
		return this;
	}

	@Override
	public SnapshotBuilder addFooterMetadata(String key, String value) {
		Objects.requireNonNull(key, "metadata key cannot be null");
		Objects.requireNonNull(value, "metadata value cannot be null");
		stringMetadata.put(key, value);
		return this;
	}

	@Override
	public SnapshotBuilder addFooterMetadata(String key, byte[] payload) {
		Objects.requireNonNull(key, "metadata key cannot be null");
		Objects.requireNonNull(payload, "metadata payload cannot be null");
		binaryMetadata.put(key, payload);
		return this;
	}

	@Override
	public void writeTo(WritableByteChannel channel) throws IOException {
		Objects.requireNonNull(channel, "channel cannot be null");

		boolean createdTempStaging = false;
		Path effectiveStagingDir = stagingDirectory;
		if (effectiveStagingDir == null) {
			effectiveStagingDir = Files.createTempDirectory("impulse_stage_");
			createdTempStaging = true;
		} else {
			Files.createDirectories(effectiveStagingDir);
		}

		ExternalSortStaging staging = new ExternalSortStaging(effectiveStagingDir, stagingMemoryLimit);
		List<ExternalSortStaging.TopologyFiles> stagedFilesToClean = new ArrayList<>();
		List<Path> stagedTempFiles = new ArrayList<>();

		try {
			if (privateKey != null) {
				throw new UnsupportedOperationException(
						"StreamingSnapshotWriter cryptographic signing is not yet implemented for v0.11; use impulse-cli");
			}

			// 1. Assign IDs & fail-fast validate unsupported or invalid configurations
			List<String> domainNames = new ArrayList<>(domains.keySet());
			if (domainNames.size() > 0xFFFF) {
				throw new IllegalArgumentException("Domain count exceeds uint16 limit: " + domainNames.size());
			}
			Map<String, Integer> domainNameToId = new HashMap<>();
			for (int i = 0; i < domainNames.size(); i++) {
				String dName = domainNames.get(i);
				DomainDefinition dom = domains.get(dName);
				if (dom.hasPrimaryKeyIndex()) {
					throw new UnsupportedOperationException(
							"StreamingSnapshotWriter does not yet support primary key indices on domain '" + dName
									+ "'; use impulse-cli");
				}
				long card = dom.getCardinality();
				PrimitiveWidth idWidth = dom.getIdWidth();
				if ((idWidth == PrimitiveWidth.UINT16 && card > 0x10000L)
						|| (idWidth == PrimitiveWidth.UINT32 && card > 0x1_0000_0000L)) {
					throw new IllegalArgumentException("Domain '" + dName + "' cardinality " + card
							+ " exceeds configured idWidth " + idWidth + " capacity");
				}
				domainNameToId.put(dName, i);
			}

			List<String> relationNames = new ArrayList<>(relations.keySet());
			if (relationNames.size() > 0xFFFF) {
				throw new IllegalArgumentException("Relation count exceeds uint16 limit: " + relationNames.size());
			}
			// Spec §3.3: Relation Directory MUST be ordered by (SrcDomainID, TgtDomainID)
			relationNames.sort((a, b) -> {
				RelationDefinition ra = relations.get(a);
				RelationDefinition rb = relations.get(b);
				int sa = domainNameToId.getOrDefault(ra.getSourceDomain(), Integer.MAX_VALUE);
				int sb = domainNameToId.getOrDefault(rb.getSourceDomain(), Integer.MAX_VALUE);
				if (sa != sb) {
					return Integer.compare(sa, sb);
				}
				int ta = domainNameToId.getOrDefault(ra.getTargetDomain(), Integer.MAX_VALUE);
				int tb = domainNameToId.getOrDefault(rb.getTargetDomain(), Integer.MAX_VALUE);
				return Integer.compare(ta, tb);
			});
			for (String rName : relationNames) {
				RelationDefinition relDef = relations.get(rName);
				if (!relDef.getAttributes().isEmpty()) {
					throw new UnsupportedOperationException(
							"StreamingSnapshotWriter does not yet support relation edge attributes on '" + rName
									+ "'; use impulse-cli");
				}
				if (relDef.includesTopology(Topology.COO)) {
					throw new UnsupportedOperationException(
							"StreamingSnapshotWriter does not yet support Topology.COO on '" + rName
									+ "'; use impulse-cli");
				}
				for (Map.Entry<Topology, CompressionScheme> topo : relDef.getTopologies().entrySet()) {
					if (topo.getValue() != CompressionScheme.RAW) {
						throw new UnsupportedOperationException("StreamingSnapshotWriter does not yet support "
								+ topo.getValue() + " compression on '" + rName + "'; use impulse-cli");
					}
				}
			}

			// 2. Build Shared String Table
			ByteArrayOutputStream stringPoolOut = new ByteArrayOutputStream();
			stringPoolOut.write(0); // Offset 0 is empty string
			Map<String, Integer> stringMap = new HashMap<>();
			stringMap.put("", 0);

			var getOrAddString = new Object() {
				int apply(String s) {
					if (s == null || s.isEmpty())
						return 0;
					Integer existing = stringMap.get(s);
					if (existing != null)
						return existing;
					int off = stringPoolOut.size();
					byte[] b = s.getBytes(StandardCharsets.UTF_8);
					stringPoolOut.write(b, 0, b.length);
					stringPoolOut.write(0); // null-terminate
					stringMap.put(s, off);
					return off;
				}
			};

			for (String dName : domainNames) {
				getOrAddString.apply(dName);
				DomainDefinition dom = domains.get(dName);
				if (specVersion >= 10 && dom != null) {
					for (String aName : dom.getAttributes().keySet()) {
						getOrAddString.apply(aName);
					}
				}
			}
			for (String rName : relationNames) {
				getOrAddString.apply(rName);
			}

			// 3. Stage Domain Attributes
			record StagedDomainAttr(String name, byte typeCode, int dimension, int precision, int scale, long dataBytes,
					Path dataFile, long validityBytes, Path valFile, long offsBytes, Path offsFile) {
			}

			List<List<StagedDomainAttr>> stagedDomainAttrs = new ArrayList<>();
			for (int dId = 0; dId < domainNames.size(); dId++) {
				String dName = domainNames.get(dId);
				DomainDefinition dom = domains.get(dName);
				List<StagedDomainAttr> attrs = new ArrayList<>();

				if (specVersion >= 10 && dom != null) {
					if (dom.getAttributes().size() > 0xFFFF) {
						throw new IllegalArgumentException(
								"Attribute count exceeds uint16 limit on domain '" + dName + "'");
					}
					int aIdx = 0;
					for (Map.Entry<String, AttributeDataSource> entry : dom.getAttributes().entrySet()) {
						String aName = entry.getKey();
						AttributeDataSource ads = entry.getValue();
						DataType dt = ads.dataType();
						if (dt.isVariableLength() || dt.baseCode() == DataType.BOOL.baseCode()) {
							throw new UnsupportedOperationException(
									"StreamingSnapshotWriter does not yet support attribute DataType." + dt
											+ " on domain '" + dName + "." + aName + "'; use impulse-cli");
						}
						Nullability nullability = ads.nullability();
						byte typeCode = dt.typeCode(nullability);
						int dimension = dt.dimension();
						boolean isNullable = (nullability == Nullability.NULLABLE);

						Path valFile = null;
						long valBytes = 0L;
						Path dataFile = null;
						long dataBytes = 0L;
						long cardinality = dom.getCardinality();

						if (cardinality > 0) {
							AttributeChunkIterator it = ads.iterator();
							if (it == null) {
								throw new IllegalArgumentException(
										"AttributeDataSource iterator cannot be null for non-empty domain '" + dName
												+ "." + aName + "'");
							}

							dataFile = Files.createTempFile(effectiveStagingDir,
									"dom_" + dId + "_attr_" + aIdx + "_data_", ".bin");
							stagedTempFiles.add(dataFile);
							if (isNullable) {
								valFile = Files.createTempFile(effectiveStagingDir,
										"dom_" + dId + "_attr_" + aIdx + "_val_", ".bin");
								stagedTempFiles.add(valFile);
							}

							int elemBytes = Math.max(1, dt.totalValueBytes());
							int chunkSize = (int) Math.min(65536L, cardinality);
							long chunkByteSize = (long) chunkSize * elemBytes;
							boolean[] chunkValidity = isNullable ? new boolean[chunkSize] : null;
							long totalRead = 0L;

							try (OffHeapArena chunkArena = OffHeapArena.ofConfined();
									FileChannel fc = FileChannel.open(dataFile, StandardOpenOption.CREATE,
											StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
									FileChannel valFc = isNullable
											? FileChannel.open(valFile, StandardOpenOption.CREATE,
													StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
											: null) {
								OffHeapSlice buf = chunkArena.allocate(chunkByteSize, 128L);
								ByteBuffer valBuf = isNullable ? ByteBuffer.allocate(8192) : null;
								byte currentValByte = 0;
								long bitIndex = 0L;

								while (it.hasNext()) {
									int count;
									if (isNullable) {
										Arrays.fill(chunkValidity, false);
										count = it.nextChunk(buf, chunkValidity, chunkSize);
									} else {
										count = it.nextChunk(buf, chunkSize);
									}
									if (count < 0 || count > chunkSize) {
										throw new IllegalArgumentException(
												"AttributeChunkIterator returned invalid count " + count + " (limit="
														+ chunkSize + ") for '" + dName + "." + aName + "'");
									}
									if (count == 0) {
										break;
									}
									if (totalRead + count > cardinality) {
										throw new IllegalArgumentException("Attribute value count exceeds domain '"
												+ dName + "' cardinality (" + cardinality + ") on '" + aName + "'");
									}

									long bytesToWrite = (long) count * elemBytes;
									ByteBuffer writeBuf = buf.asByteBuffer(0L, bytesToWrite);
									while (writeBuf.hasRemaining()) {
										fc.write(writeBuf);
									}
									dataBytes += bytesToWrite;

									if (isNullable) {
										for (int i = 0; i < count; i++) {
											if (chunkValidity[i]) {
												currentValByte |= (byte) (1 << (int) (bitIndex & 7L));
											}
											bitIndex++;
											if ((bitIndex & 7L) == 0L) {
												if (!valBuf.hasRemaining()) {
													flushBuffer(valFc, valBuf);
												}
												valBuf.put(currentValByte);
												currentValByte = 0;
											}
										}
									}
									totalRead += count;
								}

								if (totalRead != cardinality) {
									throw new IllegalArgumentException("Attribute value count mismatch on '" + dName
											+ "." + aName + "': declared=" + cardinality + ", actual=" + totalRead);
								}

								if (isNullable) {
									if ((bitIndex & 7L) != 0L) {
										if (!valBuf.hasRemaining()) {
											flushBuffer(valFc, valBuf);
										}
										valBuf.put(currentValByte);
									}
									long bytesWritten = (bitIndex + 7L) / 8L;
									long rawBitmapBytes = ((cardinality + 63L) / 64L) * 8L;
									long paddedBitmapBytes = (rawBitmapBytes + 127L) & ~127L;
									long zeroPad = paddedBitmapBytes - bytesWritten;
									while (zeroPad > 0L) {
										if (!valBuf.hasRemaining()) {
											flushBuffer(valFc, valBuf);
										}
										valBuf.put((byte) 0);
										zeroPad--;
									}
									flushBuffer(valFc, valBuf);
									valBytes = paddedBitmapBytes;
								}
							}
						}

						attrs.add(new StagedDomainAttr(aName, typeCode, dimension, dt.precision(), dt.scale(),
								dataBytes, dataFile, valBytes, valFile, 0L, null));
						aIdx++;
					}
				}
				stagedDomainAttrs.add(attrs);
			}

			// 4. Stage Relation Topologies to files
			record StagedRel(int relId, int srcDomId, int tgtDomId, int tgtIdWidth, int edgeIndexWidth, long nodeCount,
					long edgeCount, ExternalSortStaging.TopologyFiles csr, ExternalSortStaging.TopologyFiles csc,
					boolean hasCsc) {
			}

			List<StagedRel> stagedRelations = new ArrayList<>();

			for (int relIdx = 0; relIdx < relationNames.size(); relIdx++) {
				String rName = relationNames.get(relIdx);
				RelationDefinition relDef = relations.get(rName);
				Integer srcDomId = domainNameToId.get(relDef.getSourceDomain());
				Integer tgtDomId = domainNameToId.get(relDef.getTargetDomain());
				if (srcDomId == null || tgtDomId == null) {
					throw new IllegalStateException("Relation '" + rName + "' references undefined domain: "
							+ relDef.getSourceDomain() + " -> " + relDef.getTargetDomain());
				}

				DomainDefinition srcDom = domains.get(relDef.getSourceDomain());
				DomainDefinition tgtDom = domains.get(relDef.getTargetDomain());

				int srcIdWidth = srcDom.getIdWidth().byteSize();
				int tgtIdWidth = tgtDom.getIdWidth().byteSize();
				if (specVersion < 11 && srcIdWidth != tgtIdWidth) {
					throw new IllegalArgumentException(
							"Mixed-width bipartite relation '" + rName + "' (srcIdWidth=" + srcIdWidth + ", tgtIdWidth="
									+ tgtIdWidth + ") requires snapshot version 11 (v0.11.0); v0." + specVersion
									+ " lacks per-domain dense_id_width for mixed-width bipartite CSR/CSC");
				}

				RelationDataSource rds = relDef.getDataSource();
				long edgeCount = rds != null ? rds.getEdgeCount() : 0L;
				if (edgeCount < 0) {
					throw new IllegalArgumentException(
							"Relation '" + rName + "' declared negative edgeCount: " + edgeCount);
				}
				long srcNodeCountLong = srcDom.getCardinality();
				long tgtNodeCountLong = tgtDom.getCardinality();
				int edgeIndexWidth = selectEdgeIndexWidth(srcNodeCountLong, tgtNodeCountLong, edgeCount);

				ExternalSortStaging.TopologyFiles csrFiles = null;
				ExternalSortStaging.TopologyFiles cscFiles = null;
				boolean includeCsc = relDef.includesTopology(Topology.CSC);

				if (rds != null && edgeCount > 0) {
					if (srcNodeCountLong >= Integer.MAX_VALUE || tgtNodeCountLong >= Integer.MAX_VALUE) {
						throw new UnsupportedOperationException(
								"StreamingSnapshotWriter does not yet support materialized edges for domain cardinality >= Integer.MAX_VALUE on '"
										+ rName + "'");
					}
					int srcNodeCount = (int) srcNodeCountLong;
					int tgtNodeCount = (int) tgtNodeCountLong;
					EdgeChunkIterator edgeIt = rds.getEdges();
					if (edgeIt == null) {
						throw new IllegalArgumentException(
								"RelationDataSource.getEdges() returned null for non-empty relation '" + rName + "'");
					}
					Path prefix = effectiveStagingDir.resolve("rel_" + relIdx);

					try (OffHeapEdgeStreamReader reader = new OffHeapEdgeStreamReader(edgeIt, srcIdWidth, tgtIdWidth)) {
						csrFiles = staging.buildCsr(srcNodeCount, tgtNodeCount, edgeCount, tgtIdWidth, edgeIndexWidth,
								prefix, reader);
						stagedFilesToClean.add(csrFiles);
					}

					if (includeCsc) {
						var optCsc = rds.getTargetSortedEdges();
						if (optCsc != null && optCsc.isPresent()) {
							EdgeChunkIterator cscEdgeIt = optCsc.get();
							try (OffHeapEdgeStreamReader rawCscReader = new OffHeapEdgeStreamReader(cscEdgeIt,
									srcIdWidth, tgtIdWidth)) {
								// EdgeChunkIterator contract: srcIds = source node, tgtIds = target node
								// (sorted by target). Invert (src, tgt) so buildCsr groups by target.
								ExternalSortStaging.EdgeStreamReader swapped = new ExternalSortStaging.EdgeStreamReader() {
									@Override
									public boolean hasNext() {
										return rawCscReader.hasNext();
									}
									@Override
									public int readNextChunk() {
										return rawCscReader.readNextChunk();
									}
									@Override
									public long currentSrc(int index) {
										return rawCscReader.currentTgt(index);
									}
									@Override
									public long currentTgt(int index) {
										return rawCscReader.currentSrc(index);
									}
								};
								cscFiles = staging.buildCsr(tgtNodeCount, srcNodeCount, edgeCount, srcIdWidth,
										edgeIndexWidth, prefix.resolveSibling("csc_" + relIdx), swapped);
							}
						} else {
							cscFiles = staging.buildCscFromCsr(tgtNodeCount, edgeCount, srcIdWidth, tgtIdWidth,
									edgeIndexWidth, prefix, csrFiles.rowOffsetsFile(), csrFiles.columnTargetsFile(),
									srcNodeCount);
						}
						stagedFilesToClean.add(cscFiles);
					}
				}

				stagedRelations.add(new StagedRel(relIdx, srcDomId, tgtDomId, tgtIdWidth, edgeIndexWidth,
						srcNodeCountLong, edgeCount, csrFiles, cscFiles, includeCsc));
			}

			// Calculate Section 2 Directory Table layout length
			int poolBytes = stringPoolOut.size();
			int alignedStrTableBytes = (4 + poolBytes + 127) & ~127;

			int rawDomTableBytes = 0;
			for (int dId = 0; dId < domainNames.size(); dId++) {
				if (specVersion >= 10) {
					rawDomTableBytes += 32 + (stagedDomainAttrs.get(dId).size() * 44);
				} else {
					rawDomTableBytes += 16;
				}
			}
			int alignedDomTableBytes = (rawDomTableBytes + 127) & ~127;

			int relEntryBytes = (specVersion >= 11) ? 192 : 128;
			int rawRelTableBytes = stagedRelations.size() * relEntryBytes;
			int alignedRelTableBytes = (rawRelTableBytes + 127) & ~127;

			int totalDirLen = alignedStrTableBytes + alignedDomTableBytes + alignedRelTableBytes;
			int alignedDirLen = (totalDirLen + 4095) & ~4095;
			long payloadBaseOffset = 4096L + alignedDirLen;

			// Layout domain attribute payloads
			record AttrLayout(long valOff, long valBytes, long dataOff, long dataBytes, long offsOff, long offsBytes) {
			}
			List<List<AttrLayout>> domainAttrLayouts = new ArrayList<>();
			long currentPayloadOffset = payloadBaseOffset;

			if (specVersion >= 10) {
				for (int dId = 0; dId < domainNames.size(); dId++) {
					List<AttrLayout> layouts = new ArrayList<>();
					for (StagedDomainAttr a : stagedDomainAttrs.get(dId)) {
						long vOff = 0, vLen = 0;
						if (a.validityBytes() > 0) {
							currentPayloadOffset = (currentPayloadOffset + 127) & ~127;
							vOff = currentPayloadOffset;
							vLen = a.validityBytes();
							currentPayloadOffset += vLen;
						}
						long dOff = 0, dLen = 0;
						if (a.dataBytes() > 0) {
							currentPayloadOffset = (currentPayloadOffset + 127) & ~127;
							dOff = currentPayloadOffset;
							dLen = a.dataBytes();
							currentPayloadOffset += dLen;
						}
						long oOff = 0, oLen = 0;
						if (a.offsBytes() > 0) {
							currentPayloadOffset = (currentPayloadOffset + 127) & ~127;
							oOff = currentPayloadOffset;
							oLen = a.offsBytes();
							currentPayloadOffset += oLen;
						}
						layouts.add(new AttrLayout(vOff, vLen, dOff, dLen, oOff, oLen));
					}
					domainAttrLayouts.add(layouts);
				}
			}

			// Layout relation payload offsets
			List<ByteBuffer> relEntries = new ArrayList<>();

			for (StagedRel sr : stagedRelations) {
				currentPayloadOffset = (currentPayloadOffset + 4095) & ~4095;

				long csrRowOffOffset = 0, csrRowOffBytes = 0;
				long csrColIdxOffset = 0, csrColIdxBytes = 0;
				long cscRowOffOffset = 0, cscRowOffBytes = 0;
				long cscColIdxOffset = 0, cscColIdxBytes = 0;

				if (sr.csr != null) {
					currentPayloadOffset = (currentPayloadOffset + 127) & ~127;
					csrRowOffOffset = currentPayloadOffset;
					csrRowOffBytes = sr.csr.rowOffsetsBytes();
					currentPayloadOffset += csrRowOffBytes;

					currentPayloadOffset = (currentPayloadOffset + 127) & ~127;
					csrColIdxOffset = currentPayloadOffset;
					csrColIdxBytes = sr.csr.columnTargetsBytes();
					currentPayloadOffset += csrColIdxBytes;
				}

				if (sr.hasCsc && sr.csc != null) {
					currentPayloadOffset = (currentPayloadOffset + 127) & ~127;
					cscRowOffOffset = currentPayloadOffset;
					cscRowOffBytes = sr.csc.rowOffsetsBytes();
					currentPayloadOffset += cscRowOffBytes;

					currentPayloadOffset = (currentPayloadOffset + 127) & ~127;
					cscColIdxOffset = currentPayloadOffset;
					cscColIdxBytes = sr.csc.columnTargetsBytes();
					currentPayloadOffset += cscColIdxBytes;
				}

				String rName = relationNames.get(sr.relId);
				int rNameOff = getOrAddString.apply(rName);

				ByteBuffer relBuf = ByteBuffer.allocate(relEntryBytes).order(ByteOrder.LITTLE_ENDIAN);
				relBuf.putShort((short) sr.relId);
				relBuf.putShort((short) sr.srcDomId);
				relBuf.putShort((short) sr.tgtDomId);
				relBuf.put(CompressionScheme.RAW.encodingId()); // encoding_id = RAW (0x00)
				relBuf.put((byte) sr.tgtIdWidth);
				relBuf.put((byte) sr.edgeIndexWidth);
				relBuf.put(new byte[3]); // reserved1
				relBuf.putInt(rNameOff);
				relBuf.putLong(sr.nodeCount);
				relBuf.putLong(sr.edgeCount);
				relBuf.putLong(computeSectionFeatures(specVersion, sr.tgtIdWidth));
				relBuf.putLong(csrRowOffOffset);
				relBuf.putLong(csrRowOffBytes);
				relBuf.putLong(csrColIdxOffset);
				relBuf.putLong(csrColIdxBytes);
				relBuf.putLong(cscRowOffOffset);
				relBuf.putLong(cscRowOffBytes);
				relBuf.putLong(cscColIdxOffset);
				relBuf.putLong(cscColIdxBytes);
				relBuf.putShort((short) 0); // attr_count
				relBuf.put(new byte[22]); // reserved2
				if (specVersion >= 11) {
					relBuf.put(new byte[64]); // v0.11 COO block (absent)
				}
				relEntries.add(relBuf);
			}

			// 5. Build Section 2 Directory Table
			ByteArrayOutputStream dirTableOut = new ByteArrayOutputStream();

			ByteBuffer strHdrBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
			strHdrBuf.putInt(poolBytes);
			dirTableOut.write(strHdrBuf.array());
			dirTableOut.write(stringPoolOut.toByteArray());

			align128(dirTableOut);

			// Domain Catalog Entries
			for (int dId = 0; dId < domainNames.size(); dId++) {
				String dName = domainNames.get(dId);
				DomainDefinition dom = domains.get(dName);
				int dNameOff = getOrAddString.apply(dName);

				if (specVersion >= 10) {
					List<StagedDomainAttr> attrs = stagedDomainAttrs.get(dId);
					List<AttrLayout> layouts = domainAttrLayouts.get(dId);

					int keyAttrIdx = -1;
					byte keyType = (byte) 0x03;
					if (dom.getPrimaryKeyAttribute() != null) {
						for (int i = 0; i < attrs.size(); i++) {
							if (attrs.get(i).name().equals(dom.getPrimaryKeyAttribute())) {
								keyAttrIdx = i;
								keyType = (byte) (attrs.get(i).typeCode() & 0x7F);
								break;
							}
						}
					}

					ByteBuffer domBuf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
					domBuf.putShort((short) dId);
					domBuf.put(keyType);
					domBuf.put(specVersion >= 11 ? dom.getIdWidth().byteSize() : (byte) 0); // dense_id_width
					domBuf.putInt(dNameOff);
					domBuf.putLong(dom.getCardinality());
					domBuf.putShort((short) attrs.size());
					domBuf.putShort((short) (keyAttrIdx >= 0 ? keyAttrIdx : 0xFFFF));
					domBuf.put(new byte[12]); // reserved2
					dirTableOut.write(domBuf.array());

					for (int a = 0; a < attrs.size(); a++) {
						StagedDomainAttr attr = attrs.get(a);
						AttrLayout l = layouts.get(a);
						int aNameOff = getOrAddString.apply(attr.name());

						boolean isNullable = (attr.typeCode() & 0x80) != 0;
						long descDataOff = isNullable ? l.valOff() : l.dataOff();
						long descDataBytes = isNullable ? (l.valBytes() + l.dataBytes()) : l.dataBytes();

						ByteBuffer descBuf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
						descBuf.putInt(aNameOff);
						descBuf.put(attr.typeCode());
						descBuf.put((byte) attr.scale()); // reserved1 (scale for DECIMAL64)
						descBuf.putShort((short) attr.precision()); // reserved2 (precision for DECIMAL64)
						descBuf.putInt(attr.dimension());
						descBuf.putLong(descDataOff);
						descBuf.putLong(descDataBytes);
						descBuf.putLong(l.offsOff());
						descBuf.putLong(l.offsBytes());
						dirTableOut.write(descBuf.array());
					}
				} else {
					ByteBuffer domBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
					domBuf.putShort((short) dId);
					domBuf.put((byte) 0x03); // key_type
					domBuf.put((byte) 0); // reserved
					domBuf.putInt(dNameOff);
					domBuf.putLong(dom.getCardinality());
					dirTableOut.write(domBuf.array());
				}
			}

			align128(dirTableOut);

			// Add relation entries to directory table
			for (ByteBuffer rb : relEntries) {
				dirTableOut.write(rb.array());
			}
			align128(dirTableOut);
			align4k(dirTableOut);

			if (dirTableOut.size() != alignedDirLen) {
				throw new IllegalStateException("Directory table layout size mismatch: expected=" + alignedDirLen
						+ ", actual=" + dirTableOut.size());
			}

			// 6. Build Header Page 0 (4096 bytes)
			ByteBuffer hdrBuf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
			hdrBuf.putInt(SPEC_MAGIC);
			hdrBuf.putShort(specVersion);
			hdrBuf.putInt(4096); // data_offset
			hdrBuf.putShort((short) domainNames.size());
			hdrBuf.putShort((short) relationNames.size());
			hdrBuf.putLong(System.currentTimeMillis());
			hdrBuf.putLong(1L); // required_features (4KB_PAGE_ALIGNED)
			hdrBuf.putLong(0L); // footer_directory_offset
			hdrBuf.putLong(0L); // footer_directory_bytes
			UUID snapUuid = UUID.randomUUID();
			ByteBuffer uuidBuf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
			uuidBuf.putLong(snapUuid.getMostSignificantBits());
			uuidBuf.putLong(snapUuid.getLeastSignificantBits());
			hdrBuf.put(uuidBuf.array());

			// Compute CRC-16-CCITT over bytes [0x00 .. 0x3D]
			byte[] hdrBytes = hdrBuf.array();
			short crc = (short) computeCrc16(hdrBytes, 0, 0x3E);
			hdrBuf.putShort(0x3E, crc);

			if (specVersion >= 10) {
				hdrBuf.putShort(0x40, (short) 0); // index_count = 0
			}

			// 7. Stream all payload bytes [0, footer_start) with rolling SHA-256
			MessageDigest sha256;
			try {
				sha256 = MessageDigest.getInstance("SHA-256");
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException("SHA-256 not available", e);
			}

			DigestWritableChannel digestChannel = new DigestWritableChannel(channel, sha256);

			// Write Header Page 0
			hdrBuf.position(0);
			digestChannel.write(hdrBuf);

			// Write Section 2 Directory Table
			ByteBuffer dirBuf = ByteBuffer.wrap(dirTableOut.toByteArray());
			digestChannel.write(dirBuf);

			// Stream Domain Attribute Payloads
			long currentStreamOffset = payloadBaseOffset;
			byte[] pad128 = new byte[128];
			byte[] pad4k = new byte[4096];

			if (specVersion >= 10) {
				for (int dId = 0; dId < domainNames.size(); dId++) {
					List<StagedDomainAttr> attrs = stagedDomainAttrs.get(dId);
					for (StagedDomainAttr a : attrs) {
						if (a.valFile() != null && a.validityBytes() > 0) {
							currentStreamOffset = writeStagedFileAligned(digestChannel, a.valFile(),
									currentStreamOffset, pad128);
						}
						if (a.dataFile() != null && a.dataBytes() > 0) {
							currentStreamOffset = writeStagedFileAligned(digestChannel, a.dataFile(),
									currentStreamOffset, pad128);
						}
						if (a.offsFile() != null && a.offsBytes() > 0) {
							currentStreamOffset = writeStagedFileAligned(digestChannel, a.offsFile(),
									currentStreamOffset, pad128);
						}
					}
				}
			}

			// Stream Relation Payloads
			for (StagedRel sr : stagedRelations) {
				long target4k = (currentStreamOffset + 4095) & ~4095;
				if (target4k > currentStreamOffset) {
					int diff = (int) (target4k - currentStreamOffset);
					digestChannel.write(ByteBuffer.wrap(pad4k, 0, diff));
					currentStreamOffset = target4k;
				}

				if (sr.csr != null) {
					currentStreamOffset = writeStagedFileAligned(digestChannel, sr.csr.rowOffsetsFile(),
							currentStreamOffset, pad128);
					currentStreamOffset = writeStagedFileAligned(digestChannel, sr.csr.columnTargetsFile(),
							currentStreamOffset, pad128);
				}

				if (sr.hasCsc && sr.csc != null) {
					currentStreamOffset = writeStagedFileAligned(digestChannel, sr.csc.rowOffsetsFile(),
							currentStreamOffset, pad128);
					currentStreamOffset = writeStagedFileAligned(digestChannel, sr.csc.columnTargetsFile(),
							currentStreamOffset, pad128);
				}
			}

			// 8. Write Footer Block (4KB aligned) per FORMAT_SPECIFICATION.md §6.3
			long footerStartOffset = (currentStreamOffset + 4095) & ~4095;
			if (footerStartOffset > currentStreamOffset) {
				int diff = (int) (footerStartOffset - currentStreamOffset);
				digestChannel.write(ByteBuffer.wrap(pad4k, 0, diff));
				currentStreamOffset = footerStartOffset;
			}
			if (digestChannel.bytesWritten() != footerStartOffset) {
				throw new IllegalStateException("Digested byte count mismatch before footer: expected="
						+ footerStartOffset + ", actual=" + digestChannel.bytesWritten());
			}

			// Canonical SHA-256 digest over [0, footer_start) stored as 64-char lowercase
			// hex under "impulse.sha256"
			String payloadSha256Hex = HexFormat.of().formatHex(sha256.digest());

			ByteArrayOutputStream footerOut = new ByteArrayOutputStream();

			Map<String, byte[]> allMetadata = new LinkedHashMap<>();
			for (var e : stringMetadata.entrySet()) {
				allMetadata.put(e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
			}
			allMetadata.putAll(binaryMetadata);
			allMetadata.put(FOOTER_SHA256_KEY, payloadSha256Hex.getBytes(StandardCharsets.UTF_8));

			ByteBuffer metaCountBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
			metaCountBuf.putInt(allMetadata.size());
			footerOut.write(metaCountBuf.array());

			for (var entry : allMetadata.entrySet()) {
				byte[] kb = entry.getKey().getBytes(StandardCharsets.UTF_8);
				if (kb.length > 0xFFFF) {
					throw new IllegalArgumentException(
							"Footer metadata key exceeds uint16 byte length limit: " + entry.getKey());
				}
				ByteBuffer kBuf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN);
				kBuf.putShort((short) kb.length);
				footerOut.write(kBuf.array());
				footerOut.write(kb);

				byte[] vb = entry.getValue();
				ByteBuffer vBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
				vBuf.putInt(vb.length);
				footerOut.write(vBuf.array());
				footerOut.write(vb);
			}

			// Pad footer so total file size satisfies 128-byte hardware alignment,
			// with 16-byte trailer remaining strictly at EOF (file_size - 16).
			int footerPadRem = (footerOut.size() + 16) % 128;
			if (footerPadRem != 0) {
				footerOut.write(new byte[128 - footerPadRem]);
			}

			// 16-byte Footer Trailer at EOF
			long footerLen = footerOut.size() + 16L;
			ByteBuffer trailerBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
			trailerBuf.putLong(footerLen);
			trailerBuf.putInt(specVersion);
			trailerBuf.putInt(SPEC_MAGIC); // 0x494D5053
			footerOut.write(trailerBuf.array());

			// Write entire footer (looping against partial channel writes)
			ByteBuffer footerBuf = ByteBuffer.wrap(footerOut.toByteArray());
			while (footerBuf.hasRemaining()) {
				channel.write(footerBuf);
			}

		} finally {
			for (var f : stagedFilesToClean) {
				f.close();
			}
			System.Logger log = System.getLogger(StreamingSnapshotWriter.class.getName());
			for (var tf : stagedTempFiles) {
				try {
					Files.deleteIfExists(tf);
				} catch (IOException e) {
					log.log(System.Logger.Level.DEBUG, "Failed to delete staged temp file " + tf, e);
				}
			}
			if (createdTempStaging && effectiveStagingDir != null) {
				try {
					Files.deleteIfExists(effectiveStagingDir);
				} catch (IOException e) {
					log.log(System.Logger.Level.DEBUG, "Failed to delete temp staging dir " + effectiveStagingDir, e);
				}
			}
		}
	}

	private static void flushBuffer(FileChannel ch, ByteBuffer buf) throws IOException {
		if (buf.position() == 0) {
			return;
		}
		buf.flip();
		while (buf.hasRemaining()) {
			ch.write(buf);
		}
		buf.clear();
	}

	private static long writeStagedFileAligned(WritableByteChannel channel, Path file, long currentOffset,
			byte[] pad128) throws IOException {
		long target128 = (currentOffset + 127) & ~127;
		if (target128 > currentOffset) {
			int diff = (int) (target128 - currentOffset);
			channel.write(ByteBuffer.wrap(pad128, 0, diff));
			currentOffset = target128;
		}

		try (FileChannel fileChannel = FileChannel.open(file, StandardOpenOption.READ)) {
			ByteBuffer buf = ByteBuffer.allocateDirect(256 * 1024);
			while (fileChannel.read(buf) > 0) {
				buf.flip();
				while (buf.hasRemaining()) {
					channel.write(buf);
				}
				currentOffset += buf.position();
				buf.clear();
			}
		}
		return currentOffset;
	}

	private static void align128(ByteArrayOutputStream out) throws IOException {
		int rem = out.size() % 128;
		if (rem != 0) {
			out.write(new byte[128 - rem]);
		}
	}

	private static void align4k(ByteArrayOutputStream out) throws IOException {
		int rem = out.size() % 4096;
		if (rem != 0) {
			out.write(new byte[4096 - rem]);
		}
	}

	private static int computeCrc16(byte[] data, int off, int len) {
		int crc = 0xFFFF;
		for (int i = off; i < off + len; i++) {
			crc ^= (data[i] & 0xFF) << 8;
			for (int j = 0; j < 8; j++) {
				if ((crc & 0x8000) != 0) {
					crc = (crc << 1) ^ 0x1021;
				} else {
					crc <<= 1;
				}
			}
		}
		return crc & 0xFFFF;
	}

	private static final class DigestWritableChannel implements WritableByteChannel {
		private final WritableByteChannel delegate;
		private final MessageDigest digest;
		private long bytesWritten;

		DigestWritableChannel(WritableByteChannel delegate, MessageDigest digest) {
			this.delegate = delegate;
			this.digest = digest;
		}

		long bytesWritten() {
			return bytesWritten;
		}

		@Override
		public int write(ByteBuffer src) throws IOException {
			int remaining = src.remaining();
			digest.update(src.duplicate());
			while (src.hasRemaining()) {
				delegate.write(src);
			}
			bytesWritten += remaining;
			return remaining;
		}

		@Override
		public boolean isOpen() {
			return delegate.isOpen();
		}

		@Override
		public void close() throws IOException {
			delegate.close();
		}
	}

	private static final class OffHeapEdgeStreamReader implements ExternalSortStaging.EdgeStreamReader, AutoCloseable {
		private static final int CHUNK_LIMIT = 65536;
		private final EdgeChunkIterator iterator;
		private final int srcIdWidth;
		private final int tgtIdWidth;
		private final OffHeapArena arena;
		private final OffHeapSlice srcSeg;
		private final OffHeapSlice tgtSeg;

		OffHeapEdgeStreamReader(EdgeChunkIterator iterator, int srcIdWidth, int tgtIdWidth) {
			this.iterator = iterator;
			this.srcIdWidth = srcIdWidth;
			this.tgtIdWidth = tgtIdWidth;
			this.arena = OffHeapArena.ofConfined();
			this.srcSeg = arena.allocate((long) CHUNK_LIMIT * srcIdWidth, 128L);
			this.tgtSeg = arena.allocate((long) CHUNK_LIMIT * tgtIdWidth, 128L);
		}

		@Override
		public void close() {
			try {
				if (iterator != null) {
					iterator.close();
				}
			} catch (Exception e) {
				System.getLogger(StreamingSnapshotWriter.class.getName()).log(System.Logger.Level.WARNING,
						"Failed to close edge stream iterator during staging cleanup", e);
			} finally {
				arena.close();
			}
		}

		@Override
		public boolean hasNext() {
			return iterator.hasNext();
		}

		@Override
		public int readNextChunk() {
			return iterator.nextChunk(srcSeg, tgtSeg, CHUNK_LIMIT);
		}

		@Override
		public long currentSrc(int index) {
			return srcSeg.readUnsignedWidthLE(index, srcIdWidth);
		}

		@Override
		public long currentTgt(int index) {
			return tgtSeg.readUnsignedWidthLE(index, tgtIdWidth);
		}

		@Override
		public ByteBuffer currentTgtBuffer(int count, int tgtIdWidth) {
			return tgtSeg.asByteBuffer(0L, (long) count * tgtIdWidth);
		}
	}
}
