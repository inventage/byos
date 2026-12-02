package example

import org.junit.platform.launcher.LauncherSession
import org.junit.platform.launcher.LauncherSessionListener
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile

/**
 * Starts the sakila database once per test run on a random port and points `executeJooqQuery` at it.
 * Registered through META-INF/services, so it also runs when tests are started from the IDE.
 */
class SakilaDatabase : LauncherSessionListener {
    private var container: PostgreSQLContainer? = null

    override fun launcherSessionOpened(session: LauncherSession) {
        val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:17"))
            .withDatabaseName("sakila")
            .withUsername("postgres")
            .withPassword("postgres")
            // The dump uses COPY ... FROM stdin, which only psql can load, so let the image's init run it.
            .withCopyFileToContainer(
                MountableFile.forClasspathResource("full_dump.sql"),
                "/docker-entrypoint-initdb.d/full_dump.sql"
            )
        postgres.start()
        container = postgres
        System.setProperty("byos.jdbc.url", postgres.jdbcUrl)
    }

    override fun launcherSessionClosed(session: LauncherSession) {
        container?.stop()
        container = null
        System.clearProperty("byos.jdbc.url")
    }
}
