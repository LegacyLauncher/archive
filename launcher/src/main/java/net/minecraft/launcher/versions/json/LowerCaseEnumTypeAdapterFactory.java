package net.minecraft.launcher.versions.json;

import com.google.gson.Gson;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import lombok.SneakyThrows;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class LowerCaseEnumTypeAdapterFactory implements TypeAdapterFactory {
    @Override
    public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
        Class<?> rawType = type.getRawType();
        if (!rawType.isEnum())
            return null;

        final Map<String, Object> keyToEnumMapping = new HashMap<>();
        final Map<Object, String> enumToKeyMapping = new HashMap<>();

        for (Object constant : rawType.getEnumConstants()) {
            SerializedName serializedName = serializedNameOf(constant, rawType);
            String key;
            if (serializedName != null) {
                key = serializedName.value();

                for (String alternate : serializedName.alternate()) {
                    keyToEnumMapping.put(alternate, constant);
                }

            } else {
                key = nameOf(constant).toLowerCase(Locale.ROOT);
            }

            keyToEnumMapping.put(key, constant);
            enumToKeyMapping.put(constant, key);
        }

        return new TypeAdapter<T>() {
            @Override
            public void write(JsonWriter out, Object value) throws IOException {
                if (value == null)
                    out.nullValue();
                else
                    out.value(enumToKeyMapping.get(value));
            }

            @Override
            @SuppressWarnings("unchecked")
            public T read(JsonReader reader) throws IOException {
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    return null;
                }
                return (T) keyToEnumMapping.get(reader.nextString());
            }
        };
    }

    private static String nameOf(Object constant) {
        return ((Enum<?>) constant).name();
    }

    @SneakyThrows
    private static SerializedName serializedNameOf(Object constant, Class<?> rawType) {
        Field field = rawType.getField(nameOf(constant));
        return field.getAnnotation(SerializedName.class);
    }
}
