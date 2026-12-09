package example

import org.jooq.DSLContext
import org.jooq.ExecuteContext
import org.jooq.ExecuteListener
import org.jooq.SQLDialect
import org.jooq.conf.Settings
import org.jooq.impl.DSL
import org.jooq.impl.DefaultConfiguration
import org.jooq.impl.DefaultExecuteListenerProvider
import java.sql.DriverManager

private const val userName = "postgres"
private const val password = "postgres"
private const val defaultUrl = "jdbc:postgresql://localhost:5432/sakila"

// Integration tests point this at a throwaway container on a random port.
private val url: String
    get() = System.getProperty("byos.jdbc.url", defaultUrl)

// The connection is closed when withDsl returns, so withDsl must fetch eagerly (no fetchLazy or streams).
fun <T> executeJooqQuery(withDsl: (dsl: DSLContext) -> T): T =
    DriverManager.getConnection(url, userName, password).use { connection ->
        val configuration = DefaultConfiguration().set(connection).set(SQLDialect.POSTGRES)
        configuration.set(DefaultExecuteListenerProvider(PrettyPrinter()))
        withDsl(DSL.using(configuration))
    }

// print sql queries (see: https://www.jooq.org/doc/latest/manual/sql-execution/execute-listeners/)
class PrettyPrinter : ExecuteListener {
    override fun executeStart(ctx: ExecuteContext) {
        val create = DSL.using(
            ctx.dialect(),
            Settings().withRenderFormatted(true)
        )

        if (ctx.query() != null) {
            println(create.renderInlined(ctx.query()))
        } else if (ctx.routine() != null) {
            println(create.renderInlined(ctx.routine()))
        }
    }
}
