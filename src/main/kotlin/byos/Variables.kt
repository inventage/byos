package byos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.NullNode
import graphql.GraphQLContext
import graphql.GraphQLError
import graphql.GraphQLException
import graphql.execution.RawVariables
import graphql.execution.ValuesResolver
import graphql.language.OperationDefinition
import graphql.schema.GraphQLSchema
import java.util.Locale

private val objectMapper = ObjectMapper()

/**
 * Checks the request's variables against the operation's variable definitions, the way a GraphQL server does before
 * running a query. It applies default values, wraps a single value passed for a list type, and rejects unknown input
 * fields, invalid enum values and missing required variables.
 *
 * Variables that are omitted and have no default stay out of the returned map. Variables explicitly set to null map to
 * [NullNode].
 *
 * @throws GraphQLException if the variables don't match their definitions. The exception is also a [GraphQLError].
 */
fun coerceVariables(
    schema: GraphQLSchema,
    operation: OperationDefinition,
    variables: Map<String, JsonNode>,
    locale: Locale = Locale.ENGLISH,
): Map<String, JsonNode> {
    val raw = RawVariables.of(variables.mapValues { (_, value) -> objectMapper.convertValue(value, Any::class.java) })
    // ValuesResolver is marked @Internal in graphql-java, but it is the same coercion GraphQL.execute uses.
    val coerced = ValuesResolver.coerceVariableValues(
        schema,
        operation.variableDefinitions,
        raw,
        GraphQLContext.getDefault(),
        locale,
    )
    return coerced.toMap().mapValues { (_, value) ->
        value?.let { objectMapper.valueToTree<JsonNode>(it) } ?: NullNode.instance
    }
}

/** Turns a failed [coerceVariables] call into the `errors` entry of a GraphQL response. */
fun GraphQLException.toErrorSpecification(): Map<String, Any?> =
    (this as? GraphQLError)?.toSpecification() ?: mapOf("message" to message)
