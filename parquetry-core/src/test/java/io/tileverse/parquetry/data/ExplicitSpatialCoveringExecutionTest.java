/*
 * (c) Copyright 2026 Multiversio LLC. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.tileverse.parquetry.data;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.tileverse.parquetry.filter.Bbox;
import io.tileverse.parquetry.filter.Pred;
import io.tileverse.parquetry.filter.Predicate;
import io.tileverse.parquetry.filter.Projection;
import io.tileverse.parquetry.format.ColumnMetaData;
import io.tileverse.parquetry.format.LogicalType;
import io.tileverse.parquetry.format.ParquetFormat;
import io.tileverse.parquetry.internal.write.WriteFixtures;
import io.tileverse.parquetry.io.ByteRangeSource;
import io.tileverse.parquetry.record.ParquetRecord;
import io.tileverse.parquetry.runtime.ParquetRuntime;
import io.tileverse.parquetry.schema.ColumnPath;
import io.tileverse.parquetry.schema.ParquetSchema;
import io.tileverse.parquetry.schema.PrimitiveKind;
import io.tileverse.parquetry.schema.Repetition;
import io.tileverse.parquetry.schema.SchemaNode;
import io.tileverse.parquetry.schema.geo.geoparquet.BboxCovering;
import io.tileverse.parquetry.schema.geo.geoparquet.SpatialCoveringOverrides;
import io.tileverse.parquetry.testsupport.RecordingByteRangeSource;
import io.tileverse.parquetry.testsupport.Wkb;

class ExplicitSpatialCoveringExecutionTest {
    private static final ColumnPath GEOMETRY = ColumnPath.of("geometry");
    private static final ColumnPath ID = ColumnPath.of("id");
    private static final ColumnPath OSM_TYPE = ColumnPath.of("osm_type");
    private static final ColumnPath POSITION = ColumnPath.of("_position");
    private static final BboxCovering COVERING = BboxCovering.conventional();
    private static final Bbox QUERY = Bbox.of2d(.25, .25, .75, .75);

    @TempDir
    Path tempDir;

    private Path file;

    @BeforeEach
    void createFixture() throws Exception {
        file = tempDir.resolve("explicit-covering.parquet");
        writeRows(List.of(row(1, "way", 0, 0, 1, 1), row(2, "node", 10, 10, 11, 11)));
    }

    @Test
    void emptyRecordMaskReadsCoveringAndAttributeButNotGeometry() throws Exception {
        Span geometry = span(GEOMETRY);
        Span osmType = span(OSM_TYPE);
        try (RecordingByteRangeSource source = new RecordingByteRangeSource(ByteRangeSource.ofFile(file))) {
            ParquetFileReader reader = open(source);
            source.reset();
            try (Stream<ParquetRecord> rows =
                    reader.read(predicate(), Projection.ofPhysical(Set.of(ID)), recordOnly())) {
                assertThat(rows.map(row -> row.getInt(ID)).toList()).isEmpty();
            }
            assertThat(source.readAnyByteIn(osmType.start(), osmType.end())).isTrue();
            assertCoveringRead(source);
            assertThat(source.readAnyByteIn(geometry.start(), geometry.end())).isFalse();
        }
    }

    @Test
    void nonemptyMaskRefinesWithGeometryAndPreservesOriginalPosition() throws Exception {
        writeRows(List.of(row(1, "node", 0, 0, 1, 1), row(2, "way", 10, 10, 11, 11)));
        Span geometry = span(GEOMETRY);
        Span osmType = span(OSM_TYPE);
        try (RecordingByteRangeSource source = new RecordingByteRangeSource(ByteRangeSource.ofFile(file))) {
            ParquetFileReader reader = open(source);
            source.reset();
            List<String> results;
            try (Stream<ParquetRecord> rows = reader.read(predicate(), outputWithPosition(), recordOnly())) {
                results = rows.map(row -> row.getInt(ID) + "@" + row.getLong(POSITION))
                        .toList();
            }
            assertThat(results).containsExactly("1@0");
            assertThat(source.readAnyByteIn(osmType.start(), osmType.end())).isTrue();
            assertCoveringRead(source);
            assertThat(source.readAnyByteIn(geometry.start(), geometry.end())).isTrue();
        }
    }

    private static Predicate predicate() {
        return Pred.col(GEOMETRY).bboxIntersects(QUERY).and(Pred.col(OSM_TYPE).eq("node"));
    }

    private static Projection outputWithPosition() {
        LinkedHashSet<Projection.Column> columns = new LinkedHashSet<>();
        columns.add(new Projection.Column.Physical(ID, ID));
        columns.add(new Projection.Column.RowPosition(POSITION, 0L));
        return Projection.of(columns);
    }

    private ParquetFileReader open(ByteRangeSource source) {
        return ParquetFileReader.open(
                source,
                ParquetRuntime.defaultRuntime(),
                Optional.empty(),
                new SpatialCoveringOverrides(Map.of(GEOMETRY, COVERING)));
    }

    private static ReadOptions recordOnly() {
        return ReadOptions.builder()
                .useStatsFilter(false)
                .useColumnIndexFilter(false)
                .useBloomFilter(false)
                .readStrategy(ReadStrategy.STAGED)
                .build();
    }

    private void assertCoveringRead(RecordingByteRangeSource source) throws Exception {
        for (ColumnPath path : List.of(COVERING.xmin(), COVERING.xmax(), COVERING.ymin(), COVERING.ymax())) {
            Span bbox = span(path);
            assertThat(source.readAnyByteIn(bbox.start(), bbox.end()))
                    .as(path.dot())
                    .isTrue();
        }
    }

    private Span span(ColumnPath path) throws Exception {
        try (ByteRangeSource source = ByteRangeSource.ofFile(file)) {
            for (var chunk :
                    ParquetFormat.readFooter(source).rowGroups().getFirst().columns()) {
                ColumnMetaData metadata = chunk.metaData().orElseThrow();
                if (path.equals(ColumnPath.of(metadata.pathInSchema()))) {
                    long start = metadata.dictionaryPageOffset().orElse(metadata.dataPageOffset());
                    return new Span(start, start + metadata.totalCompressedSize());
                }
            }
        }
        throw new AssertionError(path);
    }

    private void writeRows(List<Map<ColumnPath, Object>> rows) throws Exception {
        ParquetSchema schema = schema();
        WriteOptions options = WriteOptions.builder()
                .tempDir(tempDir)
                .geoParquetMetadata(WriteOptions.GeoParquetMetadataMode.V1_1_ONLY)
                .bboxCovering(WriteOptions.CoveringMode.NONE)
                .crsEpsg("geometry", 4326)
                .build();
        try (ParquetFileWriter writer = ParquetFileWriter.create(Files.newOutputStream(file), schema, options)) {
            writer.writeBatch(WriteFixtures.batch(schema, rows));
        }
    }

    private static Map<ColumnPath, Object> row(
            int id, String osmType, double xmin, double ymin, double xmax, double ymax) {
        return Map.of(
                ID,
                id,
                OSM_TYPE,
                osmType,
                GEOMETRY,
                Wkb.fromWkt("POLYGON ((%s %s,%s %s,%s %s,%s %s,%s %s))"
                        .formatted(xmin, ymin, xmax, ymin, xmax, ymax, xmin, ymax, xmin, ymin)),
                COVERING.xmin(),
                xmin,
                COVERING.ymin(),
                ymin,
                COVERING.xmax(),
                xmax,
                COVERING.ymax(),
                ymax);
    }

    private static ParquetSchema schema() {
        SchemaNode.Group bbox = new SchemaNode.Group(
                "bbox",
                Repetition.REQUIRED,
                List.of(dbl("xmin"), dbl("ymin"), dbl("xmax"), dbl("ymax")),
                Optional.empty(),
                -1);
        return new ParquetSchema(new SchemaNode.Group(
                "schema",
                Repetition.REQUIRED,
                List.of(binary("geometry"), integer("id"), string("osm_type"), bbox),
                Optional.empty(),
                -1));
    }

    private static SchemaNode.Primitive dbl(String name) {
        return primitive(name, PrimitiveKind.DOUBLE);
    }

    private static SchemaNode.Primitive binary(String name) {
        return primitive(name, PrimitiveKind.BYTE_ARRAY);
    }

    private static SchemaNode.Primitive integer(String name) {
        return primitive(name, PrimitiveKind.INT32);
    }

    private static SchemaNode.Primitive string(String name) {
        return new SchemaNode.Primitive(
                name,
                Repetition.REQUIRED,
                PrimitiveKind.BYTE_ARRAY,
                OptionalInt.empty(),
                Optional.of(new LogicalType.StringType()),
                -1);
    }

    private static SchemaNode.Primitive primitive(String name, PrimitiveKind kind) {
        return new SchemaNode.Primitive(name, Repetition.REQUIRED, kind, OptionalInt.empty(), Optional.empty(), -1);
    }

    private record Span(long start, long end) {}
}
