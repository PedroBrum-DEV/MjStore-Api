package br.com.mjstore;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.core.JsonGenerator;

import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

public final class Json {
    private Json() {}
    public static final ObjectMapper M = new ObjectMapper()
        .configure(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, true)
        .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
        .configure(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN, true)
        .registerModule(new SimpleModule().addSerializer(Instant.class, ToStringSerializer.instance).addSerializer(LocalDate.class, ToStringSerializer.instance));

    /** Valor que vai para uma coluna jsonb. */
    public record Jsonb(Object valor) {}
    public static Jsonb pg(Object o) { return new Jsonb(o); }

    public static String str(Object o) {
        try { return M.writeValueAsString(o instanceof Instant i ? i.toString() : o); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    public static Object parse(String s) {
        try { return M.readValue(s, Object.class); } catch (JsonProcessingException e) { throw new IllegalArgumentException("JSON inválido"); }
    }
    public static Map<String, Object> map(String s) {
        try { return M.readValue(s, new TypeReference<Map<String, Object>>() {}); } catch (JsonProcessingException e) { throw new IllegalArgumentException("JSON inválido"); }
    }
}
