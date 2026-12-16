package local.agent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;

import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.skyscreamer.jsonassert.JSONAssert;
import org.skyscreamer.jsonassert.JSONCompareMode;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class ApplicationIntegrationTest {

    private static final String RUNTIME_PASSWORD = UUID.randomUUID().toString();

    // Testcontainers 2.0.5 treats a tag before @sha256 as part of the repository name.
    @Container
    static final PostgreSQLContainer DATABASE = new PostgreSQLContainer(
            "pgvector/pgvector@sha256:63e9cea029fb69c2afb405eadc3e39e40d0619028d7745d203c04fd3352d3f2d")
            .withDatabaseName("app")
            .withUsername("db_owner")
            .withPassword(UUID.randomUUID().toString())
            .withEnv("APP_DB_PASSWORD", RUNTIME_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath(Path.of("../deploy/init-runtime.sh").toAbsolutePath().normalize(), 0755),
                    "/docker-entrypoint-initdb.d/init-runtime.sh");

    @Test
    void migrateTwiceThenServeWithRestrictedCredentials() throws Exception {
        var url = "--spring.datasource.url=" + DATABASE.getJdbcUrl();
        for (int attempt = 0; attempt < 2; attempt++) {
            Application.main(new String[] {
                    "--spring.profiles.active=migrate", url,
                    "--spring.datasource.username=" + DATABASE.getUsername(),
                    "--spring.datasource.password=" + DATABASE.getPassword()
            });
        }
        try (var connection = DriverManager.getConnection(DATABASE.getJdbcUrl(),
                DATABASE.getUsername(), DATABASE.getPassword());
                var statement = connection.createStatement();
                var rows = statement.executeQuery(
                        "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(1);
        }

        try (var app = SpringApplication.run(Application.class, "--server.port=0", url,
                "--spring.profiles.active=default", "--spring.datasource.username=app_runtime",
                "--spring.datasource.password=" + RUNTIME_PASSWORD);
                var client = HttpClient.newHttpClient()) {
            assertThat(app.getBean(EntityManagerFactory.class).isOpen()).isTrue();
            assertThat(app.getBeansOfType(UserDetailsService.class)).isEmpty();
            var db = app.getBean(JdbcTemplate.class);
            assertThat(db.queryForObject("SHOW server_version_num", Integer.class)).isEqualTo(180007);
            assertThat(db.queryForObject(
                    "SELECT extversion FROM pg_extension WHERE extname = 'vector'", String.class)).isEqualTo("1.0.0");
            assertThat(db.queryForObject("SELECT '[0,0]'::vector <-> '[3,4]'::vector", Double.class)).isEqualTo(5.0);
            assertThat(db.queryForObject("SELECT current_user", String.class)).isEqualTo("app_runtime");
            assertThat(db.queryForObject("""
                    SELECT rolsuper OR rolcreatedb OR rolcreaterole
                        OR has_schema_privilege('public', 'CREATE')
                        OR has_table_privilege('flyway_schema_history', 'INSERT, UPDATE, DELETE, TRUNCATE')
                    FROM pg_roles WHERE rolname = current_user
                    """, Boolean.class)).isFalse();

            var base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
            var health = get(client, base + "/actuator/health");
            assertThat(health.statusCode()).isEqualTo(200);
            JSONAssert.assertEquals("""
                    {"groups":["liveness","readiness"],"status":"UP"}
                    """, health.body(), JSONCompareMode.STRICT);
            assertThat(get(client, base + "/").body()).contains("test-index");
            assertThat(get(client, base + "/assets/probe.txt").body()).contains("test-asset");
            for (var path : new String[] {"/actuator", "/actuator/env", "/actuator/health/liveness",
                    "/actuator/health/readiness", "/api/v1/probe", "/login"}) {
                assertThat(get(client, base + path).statusCode()).as(path).isEqualTo(403);
            }
        }
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
