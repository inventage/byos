package byos

import byos.ByosConstants.GRAPHQL_OPERATION_NAME
import byos.ByosConstants.GRAPHQL_OPERATION_QUERY
import byos.ByosConstants.GRAPHQL_RESULT_DATA
import byos.ByosConstants.GRAPHQL_RESULT_ERRORS
import byos.ByosConstants.GRAPHQL_VARIABLES
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import graphql.GraphQL
import graphql.introspection.IntrospectionQuery
import graphql.language.Document
import graphql.language.FragmentDefinition
import graphql.language.OperationDefinition
import graphql.parser.InvalidSyntaxException
import graphql.parser.Parser
import graphql.schema.GraphQLSchema
import graphql.validation.Validator
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.*

data class RequestInfo(
        val document: Document,
        val operationName: String?,
        val variables: Map<String, JsonNode>
)


class GraphQLService(val schema: GraphQLSchema, private val tableAndConditionService: TableAndConditionService, private val jooq: DSLContext) {

    private val introspectionQuery = "IntrospectionQuery"
    private val locale = Locale.ENGLISH

    private val jsonObjectMapper = ObjectMapper()

    private val schemaValidator = Validator()

    private val graphQL = GraphQL.newGraphQL(schema).build()
    private val graphqlParser = Parser()

    private val queryTranspiler =
        QueryTranspiler(
            WhereCondition(tableAndConditionService),
            schema,
            tableAndConditionService
        )

    fun extractRequestInfoFromBody(requestBody: String): RequestInfo? {
        val jsonNode = jsonObjectMapper.readTree(requestBody)

        val queries = jsonNode[GRAPHQL_OPERATION_QUERY]?.textValue()
        if (queries.isNullOrBlank()) {
            return null
        }
        val document = graphqlParser.parseDocument(queries)

        val variables =
                jsonNode[GRAPHQL_VARIABLES]?.fields()?.asSequence()?.associate { (key, value) ->
                    key to value
                }
                        ?: emptyMap()

        val operationName = jsonNode[GRAPHQL_OPERATION_NAME]?.textValue()

        return RequestInfo(document, operationName, variables)
    }

    /**
     * Runs the GraphQL request in [requestBody]. Returns null when the body has no `query`.
     * Unlike [extractRequestInfoFromBody], a body that isn't JSON or a query with a syntax error
     * comes back as an `errors` response instead of an exception.
     */
    fun executeGraphQLRequest(requestBody: String): String? {
        val requestInfo = try {
            extractRequestInfoFromBody(requestBody) ?: return null
        } catch (e: JsonProcessingException) {
            return errorResponse("Request body is not valid JSON.")
        } catch (e: InvalidSyntaxException) {
            return errorResponse(listOf(e.toInvalidSyntaxError().toSpecification()))
        }
        return executeGraphQLQuery(requestInfo)
    }

    fun executeGraphQLQuery(requestInfo: RequestInfo): String {
        val (document, operationName, _) = requestInfo

        val errors = schemaValidator.validateDocument(schema, document, locale)
        if (errors.isNotEmpty()) {
            return errorResponse(errors.map { it.toSpecification() })
        }

        val operations = document.definitions.filterIsInstance<OperationDefinition>()
        val ast = when (operationName) {
            null -> operations.singleOrNull()
                    ?: return errorResponse("Must provide operation name if query contains multiple operations.")
            else -> operations.find { it.name == operationName }
                    ?: return errorResponse("Unknown operation named '$operationName'.")
        }

        if (ast.name == introspectionQuery) {
            val result = graphQL.execute(IntrospectionQuery.INTROSPECTION_QUERY)
            return jsonObjectMapper.writeValueAsString(result.toSpecification())
        }

        val fragments = document.definitions.filterIsInstance<FragmentDefinition>()

        // Build every query before running any, so an error in a later root field stops the request before any SQL runs.
        val queryParts = try {
            queryTranspiler.buildInternalQueryTrees(ast, fragments)
                    .map { queryTranspiler.resolveInternalQueryTree(it, requestInfo.variables) }
        } catch (e: IllegalStateException) {
            // The transpiler throws these when schema and database don't match. The request itself is
            // valid and execution failed, so `data` is null: https://spec.graphql.org/October2021/#sec-Data
            return jsonObjectMapper.writeValueAsString(
                    mapOf(GRAPHQL_RESULT_DATA to null, GRAPHQL_RESULT_ERRORS to listOf(mapOf("message" to e.message)))
            )
        }
        val results = queryParts.map { jooq.fetch(jooq.renderInlined(DSL.select(it))) }

        return results.formatGraphQLResponse()
    }

    // Request errors carry no `data` key: https://spec.graphql.org/October2021/#sec-Errors.Request-errors
    private fun errorResponse(errors: List<Map<String, Any?>>): String =
            jsonObjectMapper.writeValueAsString(mapOf(GRAPHQL_RESULT_ERRORS to errors))

    private fun errorResponse(message: String?): String = errorResponse(listOf(mapOf("message" to message)))
}
