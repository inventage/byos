package byos

import com.fasterxml.jackson.databind.ObjectMapper
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class GraphQLServiceTest {
    private val schema = SchemaGenerator().makeExecutableSchema(
        SchemaParser().parse("type Query { hello: String }"),
        RuntimeWiring.newRuntimeWiring().build()
    )

    // No connection: any attempt to run SQL fails the test.
    private val service = GraphQLService(
        schema,
        object : TableAndConditionService {
            override fun getTableWithAliasFor(relation: InternalQueryNode.Relation) = error("not expected")
            override fun getConditionFor(relationshipName: String, left: org.jooq.Table<*>, right: org.jooq.Table<*>) = error("not expected")
            override fun getRelatedTable(relationshipName: String, from: org.jooq.Table<*>) = error("not expected")
        },
        DSL.using(SQLDialect.POSTGRES)
    )

    private fun execute(body: String) =
        ObjectMapper().readTree(service.executeGraphQLQuery(service.extractRequestInfoFromBody(body)!!))

    @Test
    fun `unknown operation name returns a request error`() {
        val response = execute("""{"query": "query A { hello }", "operationName": "B"}""")

        assertFalse(response.has("data"))
        assertEquals("Unknown operation named 'B'.", response["errors"][0]["message"].textValue())
    }

    @Test
    fun `several operations without operation name return a request error`() {
        val response = execute("""{"query": "query A { hello } query B { hello }"}""")

        assertFalse(response.has("data"))
        assertEquals(
            "Must provide operation name if query contains multiple operations.",
            response["errors"][0]["message"].textValue()
        )
    }
}
