package byos

import byos.ByosConstants.GRAPHQL_OPERATION_NAME
import byos.ByosConstants.GRAPHQL_OPERATION_QUERY
import byos.ByosConstants.GRAPHQL_RESULT_DATA
import byos.ByosConstants.GRAPHQL_RESULT_ERRORS
import byos.ByosConstants.GRAPHQL_VARIABLES
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import graphql.GraphQL
import graphql.introspection.IntrospectionQuery
import graphql.language.Document
import graphql.language.FragmentDefinition
import graphql.language.OperationDefinition
import graphql.parser.Parser
import graphql.schema.GraphQLSchema
import graphql.validation.Validator
import org.jooq.DSLContext
import org.jooq.Formattable
import org.jooq.JSONFormat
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

    fun executeGraphQLQuery(requestInfo: RequestInfo): String {
        val (document, operationName, _) = requestInfo

        val errors = schemaValidator.validateDocument(schema, document, locale)
        if (errors.isNotEmpty()) {
            return jsonObjectMapper.writeValueAsString(
                    mapOf(GRAPHQL_RESULT_DATA to null, GRAPHQL_RESULT_ERRORS to errors.map { it.toSpecification() })
            )
        }

        val ast =
                operationName?.let { document.getOperationDefinition(it).get() }
                        ?: document.definitions.filterIsInstance<OperationDefinition>().single()

        if (ast.name == introspectionQuery) {
            val result = graphQL.execute(IntrospectionQuery.INTROSPECTION_QUERY)
            return jsonObjectMapper.writeValueAsString(result.toSpecification())
        }

        val fragments = document.definitions.filterIsInstance<FragmentDefinition>()

        val queryTrees = queryTranspiler.buildInternalQueryTrees(ast, fragments)
        val results =
            queryTrees.map { tree -> run {}
                val queryPart = queryTranspiler.resolveInternalQueryTree(tree, requestInfo.variables)
            val sqlString = jooq.renderInlined(DSL.select(queryPart))
            jooq.fetch(sqlString)
            }

//        val results =
//            queryTrees.map { tree -> run {}
//                jooq.select(queryTranspiler.resolveInternalQueryTree(tree, requestInfo.variables)).fetch()
//            }

        return results.formatGraphQLResponse()
    }
}


// unwrap singletons and wrap in data object
fun List<Formattable>.formatGraphQLResponse(): String =
    map { it.formatJSON(GRAPHQL_FORMAT) }
        .joinToString(
            separator = ",",
            prefix = "{\"data\":{",
            postfix = "}}",
            transform = { it.substring(2, it.length - 2) }
        )

val GRAPHQL_FORMAT = JSONFormat()
    .header(false)
    .recordFormat(JSONFormat.RecordFormat.OBJECT)
