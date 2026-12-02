import org.gradle.api.file.RegularFileProperty
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile

/**
 * Throwaway sakila database for jOOQ codegen, on a random port. Gradle closes build services at the
 * end of the build, so the container is stopped even when generation fails.
 */
abstract class SakilaDatabase : BuildService<SakilaDatabase.Params>, AutoCloseable {
    interface Params : BuildServiceParameters {
        val dumpFile: RegularFileProperty
    }

    private val container = lazy {
        // The dump comes from Postgres 17 and sets transaction_timeout, which older servers reject.
        PostgreSQLContainer(DockerImageName.parse("postgres:17"))
            .withDatabaseName("sakila")
            .withUsername("postgres")
            .withPassword("postgres")
            // The dump uses COPY ... FROM stdin, which only psql can load, so let the image's init run it.
            .withCopyFileToContainer(
                MountableFile.forHostPath(parameters.dumpFile.get().asFile.toPath()),
                "/docker-entrypoint-initdb.d/full_dump.sql"
            )
            .apply { start() }
    }

    val jdbcUrl: String get() = container.value.jdbcUrl

    override fun close() {
        if (container.isInitialized()) container.value.stop()
    }
}
