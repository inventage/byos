package byos

import com.fasterxml.jackson.databind.ObjectMapper
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import org.jooq.SQLDialect
import org.jooq.Table
import org.jooq.impl.DSL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphQLServiceTest {
    private val schema = SchemaGenerator().makeExecutableSchema(
        SchemaParser().parse("type Query { films: [Film] } type Film { title: String }"),
        RuntimeWiring.newRuntimeWiring().build()
    )

    // The film table has no columns, so every field is missing from the database. There is no
    // connection either: running SQL throws, and the stubs throw AssertionError, which the service
    // doesn't catch.
    private val service = GraphQLService(
        schema,
        object : TableAndConditionService {
            override fun getTableWithAliasFor(relation: InternalQueryNode.Relation) = DSL.table("film")
            override fun getConditionFor(relationshipName: String, left: Table<*>, right: Table<*>) = throw AssertionError()
            override fun getRelatedTable(relationshipName: String, from: Table<*>) = throw AssertionError()
        },
        DSL.using(SQLDialect.POSTGRES)
    )

    private fun execute(body: String) = ObjectMapper().readTree(service.executeGraphQLRequest(body))

    @Test
    fun `unknown operation name returns a request error`() {
        val response = execute("""{"query": "query A { films { title } }", "operationName": "B"}""")

        assertFalse(response.has("data"))
        assertEquals("Unknown operation named 'B'.", response["errors"][0]["message"].textValue())
    }

    @Test
    fun `several operations without operation name return a request error`() {
        val response = execute("""{"query": "query A { films { title } } query B { films { title } }"}""")

        assertFalse(response.has("data"))
        assertEquals(
            "Must provide operation name if query contains multiple operations.",
            response["errors"][0]["message"].textValue()
        )
    }

    @Test
    fun `body that isn't JSON returns a request error`() {
        val response = execute("not json")

        assertFalse(response.has("data"))
        assertEquals("Request body is not valid JSON.", response["errors"][0]["message"].textValue())
    }

    @Test
    fun `syntax error returns a request error`() {
        val response = execute("""{"query": "{ films { title "}""")

        assertFalse(response.has("data"))
        assertTrue(response["errors"][0].has("message"))
    }

    @Test
    fun `validation error returns errors without data`() {
        val response = execute("""{"query": "{ unknownField }"}""")

        assertFalse(response.has("data"))
        assertTrue(response["errors"][0].has("message"))
    }

    @Test
    fun `field missing from the database returns its message with null data`() {
        val response = execute("""{"query": "{ films { title } }"}""")

        assertTrue(response["data"].isNull)
        assertEquals(
            "Field title does not exist on table film",
            response["errors"][0]["message"].textValue()
        )
    }
}
