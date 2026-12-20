package local.agent.knowledge;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** Independent PostgreSQL contract for the operator, constraints and query plan. */
@Testcontainers
class VectorIsolationTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer(
            "pgvector/pgvector@sha256:63e9cea029fb69c2afb405eadc3e39e40d0619028d7745d203c04fd3352d3f2d")
            .withPassword(UUID.randomUUID().toString());

    private static final String SEARCH = """
            with eligible as materialized (
                select id, embedding from samples
                where base_id = ? and space_id = ? and model_id = ? and dimension = ? and ready and not deleted
            )
            select id, 1 - (embedding <=> cast(? as vector)) as score
            from eligible order by score desc, id limit 4
            """;

    @Test
    void isolateBeforeComputingDistances() throws SQLException {
        try (var connection = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
                var sql = connection.createStatement()) {
            sql.execute("create extension vector");
            sql.execute("""
                    create temporary table samples (
                        id uuid primary key, base_id int, space_id int, model_id int, dimension int,
                        ready boolean, deleted boolean, embedding vector not null
                        check (vector_dims(embedding) = dimension and vector_norm(embedding) > 0))
                    """);
            sql.execute("create index on samples (base_id, space_id)");
            sql.execute("""
                    insert into samples
                    select ('00000000-0000-0000-0000-00000000000' || n)::uuid,
                           base, space, model, dim, ready, deleted, v::vector
                    from (values
                        (0,1,1,1,3,true,false,'[1,0,0]'),
                        (1,2,1,1,2,true,false,'[1,0]'),
                        (2,1,2,1,2,true,false,'[1,0]'),
                        (3,1,1,2,2,true,false,'[1,0]'),
                        (4,1,1,1,2,false,false,'[1,0]'),
                        (5,1,1,1,2,true,true,'[1,0]'),
                        (6,1,1,1,2,true,false,'[4,3]'),
                        (7,1,1,1,2,true,false,'[3,-4]'),
                        (8,1,1,1,2,true,false,'[3,4]')
                    ) x(n,base,space,model,dim,ready,deleted,v)
                    """);
            for (String invalid : new String[]{"[0,0]", "[1,0,0]"}) {
                try (var insert = connection.prepareStatement("""
                        insert into samples values (gen_random_uuid(),1,1,1,2,true,false,cast(? as vector))
                        """)) {
                    insert.setString(1, invalid);
                    assertThatThrownBy(insert::executeUpdate).isInstanceOfSatisfying(SQLException.class,
                            e -> assertThat(e.getSQLState()).isEqualTo("23514"));
                }
            }
            try (var query = connection.prepareStatement(SEARCH)) {
                for (int n = 1; n <= 3; n++) query.setInt(n, 1);
                query.setInt(4, 2);
                query.setString(5, "[1,0]");
                try (var rows = query.executeQuery()) {
                    for (int id = 6; id <= 8; id++) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getObject(1, UUID.class)).isEqualTo(new UUID(0, id));
                        assertThat(rows.getDouble(2)).isCloseTo(id == 6 ? 0.8 : 0.6, within(0.000001));
                    }
                    assertThat(rows.next()).isFalse();
                }
            }
            // Use compressible synthetic rows to keep the disposable fixture modest.
            sql.execute("alter table samples alter column embedding set storage extended");
            sql.execute("""
                    insert into samples
                    select gen_random_uuid(),1,1,1,1536,true,false,
                        array_prepend(i::real, array_fill(1::real, array[1535]))::vector
                    from generate_series(1,100000) as g(i)
                    """);
            sql.execute("analyze samples");
            try (var explain = connection.prepareStatement("explain (analyze, buffers) " + SEARCH)) {
                for (int n = 1; n <= 3; n++) explain.setInt(n, 1);
                explain.setInt(4, 1536);
                explain.setString(5, "[1" + ",1".repeat(1535) + "]");
                try (var rows = explain.executeQuery()) {
                    while (rows.next()) {
                        String line = rows.getString(1);
                        if (!line.contains("Filter:") && !line.contains("Key:")) {
                            System.out.println("Vector probe: " + line);
                        }
                    }
                }
            }
        }
    }
}
