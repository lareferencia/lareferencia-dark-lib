package org.lareferencia.contrib.dark.worker;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lareferencia.core.metadata.SnapshotMetadata;
import org.lareferencia.core.repository.catalog.CatalogDatabaseManager;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CatalogRecordPaginatorTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void walksIdIndexAndPreservesOrderAcrossCatalogLayouts(boolean indexedDeleted) throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + directory.resolve("catalog.db"));
        var catalog = mock(CatalogDatabaseManager.class);
        var snapshot = mock(SnapshotMetadata.class);
        when(catalog.readOnlyDataSource(snapshot)).thenReturn(source);
        try (var connection = source.getConnection(); var sql = connection.createStatement()) {
            // Reversing the constraints changes the internal name of the primary key index.
            String columns = indexedDeleted ? "id TEXT PRIMARY KEY, identifier TEXT UNIQUE"
                    : "identifier TEXT UNIQUE, id TEXT PRIMARY KEY";
            sql.execute("CREATE TABLE oai_record (" + columns
                    + ", datestamp TEXT, original_metadata_hash TEXT, deleted INTEGER NOT NULL)");
            if (indexedDeleted) sql.execute("CREATE INDEX idx_deleted ON oai_record(deleted)");
            sql.execute("""
                    INSERT INTO oai_record(id, identifier, deleted)
                    VALUES ('f','two',0),('b','four',1),('d','one',0),('a','five',0),
                           ('c','six',0),('e','three',1),('g','seven',0)
                    """);

            var expected = new ArrayList<String>();
            try (var rows = sql.executeQuery("SELECT id FROM oai_record WHERE deleted = 0 ORDER BY id")) {
                while (rows.next()) expected.add(rows.getString(1));
            }
            var pages = CatalogRecordPaginator.readOnly(snapshot, catalog);
            pages.setPageSize(2);
            assertEquals(expected.size(), pages.getTotalCount());
            assertEquals(3, pages.getTotalPages());
            var actual = new ArrayList<String>();
            for (int i = 0; i < pages.getTotalPages(); i++) {
                assertOrderedScan(connection, pages.pageSql(), i > 0);
                pages.nextPage().forEach(record -> actual.add(record.getId()));
            }
            assertEquals(expected, actual);
            assertTrue(pages.nextPage().isEmpty());

            var selected = CatalogRecordPaginator.readOnly(snapshot, catalog,
                    List.of("two", "four", "five", "two", "unknown"));
            selected.setPageSize(1);
            assertEquals(2, selected.getTotalCount());
            assertEquals("a", selected.nextPage().getContent().get(0).getId());
            assertEquals("f", selected.nextPage().getContent().get(0).getId());
            assertTrue(selected.nextPage().isEmpty());
        }
    }

    private static void assertOrderedScan(Connection connection, String query, boolean hasCursor) throws Exception {
        try (var statement = connection.prepareStatement("EXPLAIN QUERY PLAN " + query)) {
            if (hasCursor) statement.setString(1, "a");
            statement.setInt(hasCursor ? 2 : 1, 2);
            try (var rows = statement.executeQuery()) {
                var details = new ArrayList<String>();
                while (rows.next()) details.add(rows.getString("detail"));
                String plan = String.join(" ", details);
                assertFalse(plan.contains("TEMP B-TREE"), plan);
                assertTrue(plan.contains("USING INDEX"), plan);
                if (hasCursor) assertTrue(plan.contains("id>?"), plan);
            }
        }
    }
}
