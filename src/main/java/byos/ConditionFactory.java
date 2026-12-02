package byos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import graphql.language.*;
import org.jooq.Condition;
import org.jooq.Field;
import org.jooq.Table;
import org.jooq.impl.DSL;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static byos.ByosConstants.*;

// https://www.graphql-java.com/documentation/data-mapping#scalars
public class ConditionFactory {

    public static Condition getWhereCondition(
            Argument whereArgument,
            Map<String, JsonNode> variables,
            Table<?> table,
            TableAndConditionService tableAndConditionService
    ) {
        Value value = resolveVariable(whereArgument.getValue(), variables);
        // An omitted or null optional $where variable means "no filter".
        if (value == null || value instanceof NullValue) {
            return DSL.noCondition();
        }
        return getCondition(getWhereObject(value), variables, table, tableAndConditionService);
    }

    public static Value resolveVariable(Value value, Map<String, JsonNode> variables) {
        if (value instanceof VariableReference) {
            JsonNode node = variables.get(((VariableReference) value).getName());
            return node == null ? null : jsonNodeToValue(node);
        }
        return value;
    }

    public static Condition getCondition(ObjectValue objectValue, Map<String, JsonNode> variables, Table<?> table, TableAndConditionService tableAndConditionService) {
        switch (objectValue.getObjectFields().size()) {
            case 0: {
                return DSL.noCondition();
            }
            case 1: {
                return getCondition(objectValue.getObjectFields().get(0), variables, table, tableAndConditionService);
            }
            default: {
                // multiple fields conditions are "add" concatenated by default
                return DSL.and(objectValue.getObjectFields().stream()
                        .map(objectField -> getCondition(objectField, variables, table, tableAndConditionService))
                        .collect(Collectors.toSet()));
            }
        }
    }

    private static ObjectValue getWhereObject(Value value) {
        if (value instanceof ObjectValue) {
            return (ObjectValue) value;
        }
        if (value instanceof IntValue) {
            final ObjectValue build = ObjectValue.newObjectValue().objectField(ObjectField.newObjectField().name("value").value(value).build()).build();
            return build;
        }
        throw new IllegalArgumentException("Value of whereArgument must be an object");
    }

    private static Condition getCondition(ObjectField objectField, Map<String, JsonNode> variables, Table<?> table, TableAndConditionService tableAndConditionService) {
        final String name = objectField.getName();
        switch (name) {
            case CONDITION_AND: {
                return DSL.and(getConditionList(name, objectField.getValue(), variables, table, tableAndConditionService));
            }
            case CONDITION_OR: {
                return DSL.or(getConditionList(name, objectField.getValue(), variables, table, tableAndConditionService));
            }
            case CONDITION_NOT: {
                return DSL.not(getCondition((ObjectValue) resolveVariable(objectField.getValue(), variables), variables, table, tableAndConditionService));
            }
            default: {

                final Field field = table.field(name);
                if (field != null) {
                    return getCondition(field, variables, objectField.getValue());
                }
                // if the name does not match with any columns in the current table and it is is a nested object
                // (not a scalar)
                Value nestedValue = resolveVariable(objectField.getValue(), variables);
                if (tableAndConditionService != null && nestedValue instanceof ObjectValue) {
                    ObjectValue nestedWhere = (ObjectValue) nestedValue;

                    Table<?> relatedTable = tableAndConditionService.getRelatedTable(name, table);
                    if (relatedTable != null) {
                        Condition joinCondition = tableAndConditionService.getConditionFor(name, table, relatedTable);
                        Condition nestedCondition = getCondition(nestedWhere, variables, relatedTable, tableAndConditionService);
                        return DSL.exists(
                                DSL.selectOne()
                                        .from(relatedTable)
                                        .where(joinCondition)
                                        .and(nestedCondition)
                        );
                    }
                }
            }
        }
        return DSL.noCondition();
    }

    private static List<Condition> getConditionList(String operator, Value rawValue, Map<String, JsonNode> variables, Table<?> table, TableAndConditionService tableAndConditionService) {
        Value value = resolveVariable(rawValue, variables);
        // GraphQL input coercion: a single object passed where a list is expected counts as a list of one.
        List<Value> items;
        if (value instanceof ArrayValue) {
            items = ((ArrayValue) value).getValues();
        } else if (value instanceof ObjectValue) {
            items = List.of(value);
        } else {
            throw new IllegalArgumentException(operator + " expects a list of conditions, got: " + value);
        }
        return items.stream()
                .map(item -> {
                    Value resolved = resolveVariable(item, variables);
                    if (!(resolved instanceof ObjectValue)) {
                        throw new IllegalArgumentException(operator + " expects condition objects, got: " + resolved);
                    }
                    return getCondition((ObjectValue) resolved, variables, table, tableAndConditionService);
                })
                .collect(Collectors.toList());
    }

    private static Value jsonNodeToValue(JsonNode node) {
        if (node.isTextual()) {
            return StringValue.newStringValue(node.asText()).build();
        } else if (node.isInt() || node.isLong()) {
            return IntValue.newIntValue(BigInteger.valueOf(node.asLong())).build();
        } else if (node.isFloat() || node.isDouble()) {
            return FloatValue.newFloatValue(BigDecimal.valueOf(node.asDouble())).build();
        } else if (node.isBoolean()) {
            return BooleanValue.newBooleanValue(node.asBoolean()).build();
        } else if (node.isArray()) {
            ArrayValue.Builder arrayBuilder = ArrayValue.newArrayValue();
            node.forEach(element -> arrayBuilder.value(jsonNodeToValue(element)));
            return arrayBuilder.build();
        } else if (node.isObject()) {
            ObjectValue.Builder objBuilder = ObjectValue.newObjectValue();
            node.fields().forEachRemaining(entry ->
                    objBuilder.objectField(
                            ObjectField.newObjectField()
                                    .name(entry.getKey())
                                    .value(jsonNodeToValue(entry.getValue()))
                                    .build()
                    )
            );
            return objBuilder.build();
        } else if (node.isNull()) {
            return NullValue.newNullValue().build();
        }
        throw new IllegalArgumentException("Unsupported JsonNode type: " + node.getNodeType());
    }

    protected static Condition getCondition(Field field, Map<String, JsonNode> variables, Value objectValue) {
        Value resolved = resolveVariable(objectValue, variables);
        if (!(resolved instanceof ObjectValue)) {
            throw new IllegalArgumentException("Handling for value not yet implemented: " + objectValue);
        }

        List<ObjectField> objectFields = ((ObjectValue) resolved).getObjectFields();
        Condition combinedCondition = null;

        for (ObjectField objectField : objectFields) {
            Object value = extractValue(objectField.getValue(), variables);
            StringComparisonOperator.valueOf(objectField.getName());
            Condition condition = switch (StringComparisonOperator.valueOf(objectField.getName())) {
                case _eq -> field.eq(value);
                case _neq -> field.ne(value);
                case _lt -> field.lt(value);
                case _lte -> field.lessOrEqual(value);
                case _gt -> field.gt(value);
                case _gte -> field.greaterOrEqual(value);
                case _like -> field.like(value.toString());
                case _ilike -> field.likeIgnoreCase(value.toString());
                case _regex -> field.likeRegex(value.toString());
                case _iregex -> field.likeIgnoreCase(value.toString());
                case _in -> field.in(value);
                case _nin -> field.notIn(value);
                case _is_null -> field.isNull();
                default -> throw new IllegalArgumentException("nyi");
            };


            combinedCondition = (combinedCondition == null) ? condition : combinedCondition.and(condition);
        }
        return combinedCondition;
    }

    public static Object extractValue(Value value, Map<String, JsonNode> variables) {
        if (value instanceof StringValue) {
            return ((StringValue) value).getValue();
        } else if (value instanceof IntValue) {
            return ((IntValue) value).getValue();
        } else if (value instanceof BooleanValue) {
            return ((BooleanValue) value).isValue();
        } else if (value instanceof FloatValue) {
            return ((FloatValue) value).getValue();
        } else if (value instanceof ArrayValue) {
            return ((ArrayValue) value).getValues().stream().map(v -> extractValue(v, variables)).collect(Collectors.toList());
        } else if (value instanceof ObjectValue) {
            return ((ObjectValue) value).getObjectFields();
        } else if (value instanceof VariableReference) {
            final JsonNode jsonNode = variables.get(((VariableReference) value).getName());
            if (jsonNode != null) {
                if (jsonNode.isArray()) {
                    return extractArrayValue((ArrayNode) jsonNode);
                } else if (jsonNode.isObject()) {
                    return jsonNode;
                } else {
                    return jsonNode.asText();
                }
            }
            return null;
        }

        throw new IllegalArgumentException("nyi");
    }

    protected static List extractArrayValue(ArrayNode arrayNode) {
        ObjectMapper mapper = new ObjectMapper();
        return StreamSupport.stream(arrayNode.spliterator(), false)
                .map(jsonNode -> mapper.convertValue(jsonNode, Object.class)).collect(Collectors.toList());
    }

    public static IntValue extractIntValue(Value value, Map<String, JsonNode> variables) {
        if (value == null) {
            return null;
        }
        if (value instanceof IntValue) {
            return (IntValue) value;
        }
        final Object extractedValue = extractValue(value, variables);
        if (extractedValue instanceof BigDecimal) {
            return new IntValue((BigInteger) extractedValue);
        } else if (extractedValue instanceof String) {
            return new IntValue(new BigInteger((String) extractedValue));
        }
        return null;
    }
}
