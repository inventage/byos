package byos

import com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.NullNode
import graphql.GraphQLContext
import graphql.GraphQLError
import graphql.GraphQLException
import graphql.execution.RawVariables
import graphql.execution.TypeFromAST
import graphql.execution.ValuesResolver
import graphql.language.OperationDefinition
import graphql.schema.GraphQLEnumType
import graphql.schema.GraphQLInputObjectType
import graphql.schema.GraphQLList
import graphql.schema.GraphQLNonNull
import graphql.schema.GraphQLScalarType
import graphql.schema.GraphQLSchema
import graphql.schema.GraphQLType
import java.util.Locale

private val objectMapper = ObjectMapper().enable(USE_BIG_DECIMAL_FOR_FLOATS)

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
    val context = GraphQLContext.getDefault()
    val raw = RawVariables.of(variables.mapValues { (_, value) -> objectMapper.convertValue(value, Any::class.java) })
    // ValuesResolver is marked @Internal in graphql-java, but it is the same coercion GraphQL.execute uses.
    val coerced = ValuesResolver.coerceVariableValues(
        schema,
        operation.variableDefinitions,
        raw,
        context,
        locale,
    )
    val types = operation.variableDefinitions.associate { it.name to TypeFromAST.getTypeFromAST(schema, it.type) }
    return coerced.toMap().mapValues { (name, value) ->
        toJson(value, types.getValue(name), context, locale)
    }
}

// Coercion can yield non-JSON objects (e.g. OffsetDateTime). The scalar knows their external representation.
private fun toJson(value: Any?, type: GraphQLType, context: GraphQLContext, locale: Locale): JsonNode {
    if (value == null) return NullNode.instance
    return when (type) {
        is GraphQLNonNull -> toJson(value, type.wrappedType, context, locale)
        is GraphQLList -> objectMapper.createArrayNode().apply {
            (value as List<*>).forEach { add(toJson(it, type.wrappedType, context, locale)) }
        }
        is GraphQLInputObjectType -> objectMapper.createObjectNode().apply {
            (value as Map<*, *>).forEach { (key, fieldValue) ->
                val name = key as String
                set<JsonNode>(name, toJson(fieldValue, type.getFieldDefinition(name).type, context, locale))
            }
        }
        is GraphQLScalarType -> objectMapper.valueToTree(type.coercing.serialize(value, context, locale))
        is GraphQLEnumType -> objectMapper.valueToTree(type.serialize(value, context, locale))
        else -> error("Unsupported variable type: $type")
    }
}

/** Turns a failed [coerceVariables] call into the `errors` entry of a GraphQL response. */
fun GraphQLException.toErrorSpecification(): Map<String, Any?> =
    (this as? GraphQLError)?.toSpecification() ?: mapOf("message" to message)
