package me.cortex.voxy.client.config;

import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.reflect.TypeToken;
import net.minecraft.resources.ResourceLocation;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@JsonAdapter(DimensionBlacklist.Adapter.class)
final class DimensionBlacklist {
    private final List<String> entries;
    private final Map<String, Set<String>> paths = new HashMap<>();

    DimensionBlacklist(List<String> entries) {
        this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        for (String rule : this.entries) {
            if (rule == null) continue;
            int colon = rule.indexOf(':');
            if (colon < 0) continue;
            paths.computeIfAbsent(rule.substring(0, colon), key -> new HashSet<>()).add(rule.substring(colon + 1));
        }
    }

    boolean contains(ResourceLocation dimension) {
        if (paths.isEmpty() || dimension == null) return false;
        Set<String> matches = paths.get(dimension.getNamespace());
        return matches != null && (matches.contains("*") || matches.contains(dimension.getPath()));
    }

    static final class Adapter implements JsonSerializer<DimensionBlacklist>, JsonDeserializer<DimensionBlacklist> {
        private static final Type STRINGS = new TypeToken<List<String>>() {}.getType();

        @Override
        public JsonElement serialize(DimensionBlacklist rules, Type type, JsonSerializationContext context) {
            return context.serialize(rules.entries, STRINGS);
        }

        @Override
        public DimensionBlacklist deserialize(JsonElement json, Type type, JsonDeserializationContext context) {
            return new DimensionBlacklist(context.deserialize(json, STRINGS));
        }
    }
}
