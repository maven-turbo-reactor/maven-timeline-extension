package com.github.seregamorph.maven.timeline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.UncheckedIOException;

/**
 * @author Sergey Chernov
 */
public final class JsonSerializers {

    private static final JsonMapper mapper = JsonMapper.builder()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .defaultPrettyPrinter(createPrettyPrinter())
        .findAndAddModules()
        .build();

    // single line output, e.g. for JSONL
    private static final ObjectWriter compactWriter = mapper.writer()
        .without(SerializationFeature.INDENT_OUTPUT);

    public static byte[] serialize(Object obj) {
        try {
            return mapper.writeValueAsBytes(obj);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String toCompactString(Object obj) {
        try {
            return compactWriter.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    static ObjectNode createObjectNode() {
        return mapper.createObjectNode();
    }

    /**
     * Converts a bean or a map to a JSON object, applying the same serialization rules as {@link #serialize}.
     */
    static ObjectNode toObjectNode(Object obj) {
        return mapper.valueToTree(obj);
    }

    private static DefaultPrettyPrinter createPrettyPrinter() {
        DefaultPrettyPrinter prettyPrinter = new DefaultPrettyPrinter();
        DefaultPrettyPrinter.Indenter indenter = new DefaultIndenter("  ", DefaultIndenter.SYS_LF);
        prettyPrinter.indentArraysWith(indenter);
        return prettyPrinter;
    }

    private JsonSerializers() {
    }
}
