package limitforge.scenario;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Map;
import limitforge.core.Event;

/** JSON/YAML helpers with exact decimals and stable field order. */
public final class Json {
    public static final ObjectMapper JSON = configure(new ObjectMapper());
    public static final ObjectMapper YAML = configure(new ObjectMapper(new YAMLFactory()
        .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
        .disable(YAMLGenerator.Feature.SPLIT_LINES)));
    private static final JsonNodeFactory NODES = JsonNodeFactory.withExactBigDecimals(true);
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter NANOS = DateTimeFormatter.ofPattern("HH:mm:ss.SSSSSSSSS");

    private Json() {
    }

    private static ObjectMapper configure(ObjectMapper mapper) {
        mapper.setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
        mapper.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        mapper.enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
        mapper.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
        return mapper;
    }

    public static String time(LocalTime time) {
        if (time == null) return null;
        String text = time.getNano() == 0 ? SECONDS.format(time) : NANOS.format(time);
        return text.contains(".") ? text.replaceAll("0+$", "") : text;
    }

    /** An event as a flat JSON object: seq, time, type, then the event's own fields. */
    public static ObjectNode event(Event event) {
        ObjectNode node = NODES.objectNode();
        node.put("seq", event.seq());
        node.put("time", time(event.time()));
        node.put("type", event.getClass().getSimpleName());
        ObjectNode fields = (ObjectNode) toNode(event);
        fields.remove("seq");
        fields.remove("time");
        node.setAll(fields);
        return node;
    }

    /** Converts records, maps, collections, enums, decimals and times to a JSON tree. */
    public static JsonNode toNode(Object value) {
        if (value == null) return NODES.nullNode();
        if (value instanceof JsonNode node) return node;
        if (value instanceof BigDecimal decimal) return NODES.numberNode(decimal);
        if (value instanceof Long number) return NODES.numberNode(number);
        if (value instanceof Integer number) return NODES.numberNode(number);
        if (value instanceof Boolean flag) return NODES.booleanNode(flag);
        if (value instanceof Enum<?> constant) return NODES.textNode(constant.name());
        if (value instanceof LocalTime time) return NODES.textNode(time(time));
        if (value instanceof CharSequence text) return NODES.textNode(text.toString());
        if (value instanceof Map<?, ?> map) {
            ObjectNode node = NODES.objectNode();
            map.forEach((key, item) -> node.set(String.valueOf(key), toNode(item)));
            return node;
        }
        if (value instanceof Collection<?> items) {
            ArrayNode array = NODES.arrayNode();
            for (Object item : items) array.add(toNode(item));
            return array;
        }
        if (value.getClass().isRecord()) {
            ObjectNode node = NODES.objectNode();
            for (RecordComponent component : value.getClass().getRecordComponents()) {
                try {
                    Object item = component.getAccessor().invoke(value);
                    if (item != null) node.set(component.getName(), toNode(item));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
            return node;
        }
        return NODES.textNode(value.toString());
    }

    public static ObjectNode object() {
        return NODES.objectNode();
    }

    public static ArrayNode array() {
        return NODES.arrayNode();
    }

    public static String write(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String writePretty(JsonNode node) {
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
