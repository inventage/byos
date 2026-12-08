package byos

import byos.ByosConstants.AFTER
import byos.ByosConstants.OFFSET
import byos.ByosConstants.ORDER_BY
import byos.ByosConstants.WHERE
import byos.ByosConstants.DISTINCT_ON
import com.fasterxml.jackson.databind.JsonNode
import graphql.language.*
import graphql.schema.GraphQLObjectType
import graphql.schema.GraphQLSchema
import graphql.schema.GraphQLTypeUtil
import org.jooq.Condition
import org.jooq.JSON
import org.jooq.impl.DSL
import java.math.BigInteger

sealed class InternalQueryNode(val graphQLFieldName: String, val graphQLAlias: String) {
    class Relation(
        graphQLFieldName: String,
        graphQLAlias: String,
        val sqlAlias: String,
        val fieldTypeInfo: FieldTypeInfo,
        val children: List<InternalQueryNode>,
        val arguments: List<Argument>,
        val connectionInfo: ConnectionInfo?,
    ) : InternalQueryNode(graphQLFieldName, graphQLAlias)

    class Attribute(graphQLFieldName: String, graphQLAlias: String) : InternalQueryNode(graphQLFieldName, graphQLAlias)
}

data class FieldTypeInfo(val graphQLTypeName: String, val isList: Boolean) {
    val relationName = graphQLTypeName//.lowercase()
}

data class ConnectionInfo(
    val graphQLTypeName: String,
    val typenameGraphQLAliases: List<String>,
    // Null when the query selects no `edges` (only totalCount, pageInfo or __typename).
    // At most one `edges` and one `node` selection per connection is supported.
    val edgesGraphQLAlias: String?,
    val edgeGraphQLTypeName: String,
    val edgeTypenameGraphQLAliases: List<String>,
    val nodeGraphQLAlias: String?,
    val cursorGraphQLAliases: List<String>,
    val totalCountGraphQLAliases: List<String>,
    val pageInfos: List<PageInfo>
)

data class PageInfo(
    val graphQLAlias: String,
    val graphQLTypeName: String,
    val typenameGraphQLAliases: List<String>,
    val hasNextPageGraphQlAliases: List<String>,
    val endCursorGraphQlAliases: List<String>,
)

class QueryTranspiler(
    private val whereCondition: WhereCondition,
    private val schema: GraphQLSchema,
    private val tableAndConditionService: TableAndConditionService
) {

    fun buildInternalQueryTrees(
        queryDefinition: OperationDefinition,
        fragments: List<FragmentDefinition>
    ): List<InternalQueryNode.Relation> =
        getChildrenFromSelectionSet(queryDefinition.selectionSet, fragments, Counter()).map {
            it as InternalQueryNode.Relation
        }
    private fun collectFieldsFromSelectionSet(
        selectionSet: SelectionSet,
        fragments: List<FragmentDefinition>
    ): List<Field> {
        val fields = mutableListOf<Field>()

        for (selection in selectionSet.selections) {
            when (selection) {
                is Field -> fields += selection

                is FragmentSpread -> {
                    val fragment = fragments.single { it.name == selection.name }
                    fields += collectFieldsFromSelectionSet(fragment.selectionSet, fragments)
                }

                is InlineFragment -> {
                    fields += collectFieldsFromSelectionSet(selection.selectionSet, fragments)
                }
            }
        }
        return fields
    }

    private fun getChildrenFromSelectionSet(
        selectionSet: SelectionSet,
        fragments: List<FragmentDefinition>,
        counter: Counter,
        parentGraphQlTypeName: String = schema.queryType.name
    ): List<InternalQueryNode> {
        val fieldsFromSpread = collectFieldsFromSelectionSet(selectionSet, fragments)
        val result = fieldsFromSpread.map { selection ->
            val subSelectionSet = selection.selectionSet
            when {
                subSelectionSet == null -> {
                    InternalQueryNode.Attribute(
                        graphQLFieldName = selection.name,
                        graphQLAlias = selection.alias ?: selection.name
                    )
                }

                isConnection(getFieldTypeInfo(schema, selection.name, parentGraphQlTypeName).graphQLTypeName) ->
                    connectionRelation(selection, parentGraphQlTypeName, fragments, counter)

                else -> {
                    val fieldTypeInfo =
                        getFieldTypeInfo(schema, selection.name, parentGraphQlTypeName)
                    InternalQueryNode.Relation(
                        graphQLFieldName = selection.name,
                        graphQLAlias = selection.alias ?: selection.name,
                        sqlAlias = fieldTypeInfo.relationName,
                        fieldTypeInfo = fieldTypeInfo,
                        children =
                        getChildrenFromSelectionSet(
                            subSelectionSet,
                            fragments,
                            counter,
                            fieldTypeInfo.graphQLTypeName
                        ),
                        arguments = selection.arguments,
                        connectionInfo = null
                    )
                }
            }
        }
        return result
    }

    private fun isConnection(typeName: String): Boolean {
        val edgeType = schema.getObjectType(typeName).getFieldDefinition("edges")?.let { GraphQLTypeUtil.unwrapAll(it.type) }
        return edgeType is GraphQLObjectType && edgeType.getFieldDefinition("node") != null
    }

    private fun connectionRelation(
        selection: Field,
        parentGraphQlTypeName: String,
        fragments: List<FragmentDefinition>,
        counter: Counter
    ): InternalQueryNode.Relation {
        val connectionTypeName = getFieldTypeInfo(schema, selection.name, parentGraphQlTypeName).graphQLTypeName
        val edgeTypeName = getFieldTypeInfo(schema, "edges", connectionTypeName).graphQLTypeName
        val nodeTypeInfo = getFieldTypeInfo(schema, "node", edgeTypeName)

        val connectionFields = collectFieldsFromSelectionSet(selection.selectionSet, fragments)
        val edgesSelection = connectionFields.filter { it.name == "edges" }.let { if (it.isEmpty()) null else it.single() }
        val edgeFields = edgesSelection?.let { collectFieldsFromSelectionSet(it.selectionSet, fragments) }.orEmpty()
        val nodeSelection = edgesSelection?.let { edgeFields.single { it.name == "node" } }

        return InternalQueryNode.Relation(
            graphQLFieldName = selection.name,
            graphQLAlias = selection.alias ?: selection.name,
            sqlAlias = nodeTypeInfo.relationName,
            fieldTypeInfo = nodeTypeInfo,
            children = nodeSelection
                ?.let { getChildrenFromSelectionSet(it.selectionSet, fragments, counter, nodeTypeInfo.graphQLTypeName) }
                .orEmpty(),
            arguments = selection.arguments,
            connectionInfo =
            ConnectionInfo(
                graphQLTypeName = connectionTypeName,
                typenameGraphQLAliases = connectionFields.aliasesOf(ByosConstants.GRAPHQL_TYPENAME_INTROSPECTION),
                edgesGraphQLAlias = edgesSelection?.let { it.alias ?: it.name },
                edgeGraphQLTypeName = edgeTypeName,
                edgeTypenameGraphQLAliases = edgeFields.aliasesOf(ByosConstants.GRAPHQL_TYPENAME_INTROSPECTION),
                nodeGraphQLAlias = nodeSelection?.let { it.alias ?: it.name },
                cursorGraphQLAliases = edgeFields.aliasesOf(ByosConstants.CURSOR),
                totalCountGraphQLAliases = connectionFields.aliasesOf("totalCount"),
                pageInfos = connectionFields.filter { it.name == "pageInfo" }.map { pageInfoSelection ->
                    val pageInfoFields = collectFieldsFromSelectionSet(pageInfoSelection.selectionSet, fragments)
                    PageInfo(
                        graphQLAlias = pageInfoSelection.alias ?: pageInfoSelection.name,
                        graphQLTypeName = getFieldTypeInfo(schema, pageInfoSelection.name, connectionTypeName).graphQLTypeName,
                        typenameGraphQLAliases = pageInfoFields.aliasesOf(ByosConstants.GRAPHQL_TYPENAME_INTROSPECTION),
                        hasNextPageGraphQlAliases = pageInfoFields.aliasesOf("hasNextPage"),
                        endCursorGraphQlAliases = pageInfoFields.aliasesOf("endCursor"),
                    )
                }
            )
        )
    }

    private fun List<Field>.aliasesOf(fieldName: String): List<String> =
        filter { it.name == fieldName }.map { it.alias ?: it.name }

//    fun resolveInternalQueryTree(
//        relation: InternalQueryNode.Relation,
//        joinCondition: Condition = DSL.noCondition()
//    ): org.jooq.Field<JSON> {
//        return resolveInternalQueryTree(relation, Collections.emptyMap(), joinCondition)
//    }

    fun resolveInternalQueryTree(
        relation: InternalQueryNode.Relation,
        variables: Map<String, JsonNode>,
        joinCondition: Condition = DSL.noCondition()
    ): org.jooq.Field<JSON> {
        val outerTable = tableAndConditionService.getTableWithAliasFor(relation)

        val (relations, attributes) =
            relation.children.partition { it is InternalQueryNode.Relation }
        val attributeNames =
            attributes.distinctBy { it.graphQLAlias }.map { attribute ->
                if (ByosConstants.GRAPHQL_TYPENAME_INTROSPECTION.equals(attribute.graphQLFieldName)) {
                    DSL.inline(relation.fieldTypeInfo.graphQLTypeName).`as`(ByosConstants.GRAPHQL_TYPENAME_INTROSPECTION)
                }
                else {
                    outerTable
                        .field(attribute.graphQLFieldName)//.lowercase())
                        ?.`as`(attribute.graphQLAlias)
                        ?: error(
                            "Field ${attribute.graphQLFieldName} does not exist on table $outerTable"
                        )
                }
            }

        val subSelects =
            relations.map { subRelation ->
                val innerTable =
                    tableAndConditionService.getTableWithAliasFor(
                        subRelation as InternalQueryNode.Relation
                    )
                resolveInternalQueryTree(
                    subRelation,
                    variables,
                    whereCondition.getForRelationship(
                        subRelation.graphQLFieldName,
                        outerTable,
                        innerTable
                    )
                )
            }

        val (paginationArgument, otherArguments) =
            relation.arguments.partition { it.name == ByosConstants.LIMIT }
        val (orderByArgument, otherArguments2) = otherArguments.partition { it.name == ORDER_BY }
        val (afterArgument, otherArguments3) = otherArguments2.partition { it.name == AFTER }
        val (whereArgument, otherArguments4) = otherArguments3.partition { it.name == WHERE }
        val (offsetArgument, otherArguments5) = otherArguments4.partition { it.name == OFFSET }
        val (distinctOnArgument, filterArguments) = otherArguments5.partition { it.name == DISTINCT_ON }

        val distinctOnFields = (distinctOnArgument.firstOrNull()?.value as? ArrayValue)
            ?.values
            ?.mapNotNull { (it as? EnumValue)?.name }
            ?.mapNotNull { outerTable.field(it) }
            .orEmpty()


        //val limitValue = (paginationArgument.firstOrNull()?.value as IntValue?)?.value
        val limitValue = ConditionFactory.extractIntValue(paginationArgument.firstOrNull()?.value, variables)?.value
        val offsetValue = ConditionFactory.extractIntValue(offsetArgument.firstOrNull()?.value, variables)?.value

        val providedOrderCriteria: Map<org.jooq.Field<*>, String> =
            (orderByArgument.firstOrNull()?.value as? ArrayValue)
                ?.values
                ?.filterIsInstance<ObjectValue>()
                ?.flatMap { obj ->
                    obj.objectFields.mapNotNull { field ->
                        val column = outerTable.field(field.name)
                        val direction = (field.value as? EnumValue)?.name
                        if (column != null && direction != null) column to direction else null
                    }
                }
                ?.toMap(LinkedHashMap())
                .orEmpty()
        // if no primary is available, no fields are added to orderBy
        val primaryKeyFields = outerTable.primaryKey?.fields?.map { outerTable.field(it)!! } ?: emptyList<org.jooq.Field<*>>()

        val orderByFields = providedOrderCriteria.keys +
                (distinctOnFields - providedOrderCriteria.keys).toSet() +
                (primaryKeyFields - providedOrderCriteria.keys - distinctOnFields.toSet()).toSet()

        val orderByFieldsWithDirection = orderByFields
            .map {
                when (providedOrderCriteria[it]) {
                    ByosConstants.ORDER_BY_DESCENDING -> it.desc()
                    else -> it.asc()
                }
            }

        val cursor = DSL.jsonObject(*orderByFields.toTypedArray()).cast(String::class.java).`as`(ByosConstants.CURSOR)

        val afterCondition = afterArgument
            .firstOrNull()
            ?.let { whereCondition.getForAfterArgument(it, orderByFieldsWithDirection, outerTable) }
            ?: DSL.noCondition()

        val where = whereArgument.map { whereCondition.getForWhere(it, variables, outerTable)}


        val cursorRequested = relation.connectionInfo?.cursorGraphQLAliases?.isNotEmpty() ?: false
        val endCursorRequested = relation.connectionInfo?.pageInfos?.flatMap { it.endCursorGraphQlAliases }?.isNotEmpty() ?: false
        val hasNextPageRequested = relation.connectionInfo?.pageInfos?.flatMap { it.hasNextPageGraphQlAliases }?.isNotEmpty() ?: false

        val cteSelect = DSL.select()
            .apply {
                if (distinctOnFields.isNotEmpty()) {
                    distinctOn(*distinctOnFields.toTypedArray())
                }
            }
        val cte =
            DSL.name("cte")
                .`as`(
                    cteSelect.select(attributeNames)
                        .select(subSelects)
                        .apply {
                            if (cursorRequested || endCursorRequested)
                                select(cursor)
                        }
                        .apply {
                            if (hasNextPageRequested)
                                select(
                                    DSL.count()
                                        .over()
                                        .`as`("count_after_cursor")
                                )
                        }
                        .from(outerTable)
                        .where(where)
                        .and(joinCondition)
                        .and(afterCondition)
                        .orderBy(orderByFieldsWithDirection)
                        .apply { if (limitValue != null) limit(limitValue) }
                        .apply { if (offsetValue != null) offset(offsetValue) }
                )

        val totalCountSubquery =
            DSL.selectCount().from(outerTable).where(where).and(joinCondition)

        val endCursorSubquery =
            DSL.select(DSL.lastValue(DSL.field(cursor.name)).over())
                .from(cte)
                .limit(1)

        val maxCountAfterCursor =
            DSL.field(DSL.select(DSL.max(DSL.field("count_after_cursor"))).from(cte))

        fun typenameEntries(aliases: List<String>, typeName: String) =
            aliases.map { DSL.key(it).value(DSL.inline(typeName)) }.toTypedArray()

        val select = DSL.with(cte)
                .select(
                    when {
                        relation.connectionInfo != null -> {
                            val edgesAlias = relation.connectionInfo.edgesGraphQLAlias
                            val nodeAlias = relation.connectionInfo.nodeGraphQLAlias
                            DSL.jsonObject(
                                *typenameEntries(
                                    relation.connectionInfo.typenameGraphQLAliases,
                                    relation.connectionInfo.graphQLTypeName
                                ),
                                *listOfNotNull(
                                    if (edgesAlias != null && nodeAlias != null)
                                        DSL.key(
                                            edgesAlias
                                        )
                                            .value(
                                                DSL.coalesce(
                                                    DSL.jsonArrayAgg(
                                                        DSL.jsonObject(
                                                            DSL.key(
                                                                nodeAlias
                                                            )
                                                                .value(
                                                                    DSL.jsonObject(
                                                                        *attributeNames
                                                                            .toTypedArray(),
                                                                        *subSelects
                                                                            .toTypedArray()
                                                                    )
                                                                ),
                                                            *relation.connectionInfo
                                                                .cursorGraphQLAliases
                                                                .map {
                                                                    DSL.key(
                                                                        it
                                                                    )
                                                                        .value(
                                                                            DSL.field(
                                                                                cursor.name
                                                                            )
                                                                        )
                                                                }
                                                                .toTypedArray(),
                                                            *typenameEntries(
                                                                relation.connectionInfo.edgeTypenameGraphQLAliases,
                                                                relation.connectionInfo.edgeGraphQLTypeName
                                                            )
                                                        )
                                                    ),
                                                    DSL.jsonArray()
                                                )
                                            )
                                    else null
                                ).toTypedArray(),
                                *relation.connectionInfo
                                    .totalCountGraphQLAliases
                                    .map {
                                        DSL.key(it)
                                            .value(
                                                totalCountSubquery
                                            )
                                    }
                                    .toTypedArray(),
                                *relation.connectionInfo
                                    .pageInfos
                                    .map { pageInfo ->
                                        DSL.key(pageInfo.graphQLAlias)
                                            .value(
                                                DSL.jsonObject(
                                                    *typenameEntries(
                                                        pageInfo.typenameGraphQLAliases,
                                                        pageInfo.graphQLTypeName
                                                    ),
                                                    *pageInfo.hasNextPageGraphQlAliases
                                                        .map {
                                                            DSL.key(
                                                                it
                                                            )
                                                                .value(
                                                                    when (limitValue
                                                                    ) {
                                                                        null ->
                                                                            false
                                                                        BigInteger
                                                                            .ZERO ->
                                                                            true
                                                                        else ->
                                                                            maxCountAfterCursor
                                                                                .greaterThan(
                                                                                    // count_after_cursor is counted before OFFSET and LIMIT
                                                                                    limitValue + (offsetValue ?: BigInteger.ZERO)
                                                                                )
                                                                    }
                                                                )
                                                        }
                                                        .toTypedArray(),
                                                    *pageInfo.endCursorGraphQlAliases
                                                        .map {
                                                            DSL.key(
                                                                it
                                                            )
                                                                .value(
                                                                    endCursorSubquery
                                                                )
                                                        }
                                                        .toTypedArray()
                                                )
                                            )
                                    }
                                    .toTypedArray()
                            )
                        }
                        relation.fieldTypeInfo.isList -> {
                            DSL.coalesce(
                                DSL.jsonArrayAgg(
                                    DSL.jsonObject(
                                        *attributeNames
                                            .toTypedArray(),
                                        *subSelects.toTypedArray()
                                    )
                                ),
                                DSL.jsonArray()
                            )
                        }
                        else -> {
                            DSL.jsonObject(
                                *attributeNames.toTypedArray(),
                                *subSelects.toTypedArray()
                            )
                        }
                    }
                )
        // Without edges nothing aggregates the CTE rows, so selecting FROM the CTE would return one row per node,
        // or no row at all for an empty result. totalCount and pageInfo read the CTE through their own subqueries.
        val selectsFromCte = relation.connectionInfo == null || relation.connectionInfo.edgesGraphQLAlias != null
        return DSL.field(if (selectsFromCte) select.from(cte) else select)
            .`as`(relation.graphQLAlias)
    }
}

