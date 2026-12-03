package forge.gamemodes.net.rust;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.game.phase.PhaseType;
import forge.game.zone.ZoneType;
import forge.gamemodes.net.DeltaPacket;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableTypes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RustStateDecoder {

    private RustStateDecoder() {
    }

    static DeltaPacket decodeSnapshot(final JsonObject snapshot) {
        Map<Integer, Map<TrackableProperty, Object>> newObjects = decodeObjects(snapshot.getAsJsonObject("objects"));
        return new DeltaPacket(requireLong(snapshot, "sequenceNumber"), null, newObjects, 0, null);
    }

    static DeltaPacket decodeDelta(final JsonObject delta) {
        long sequenceNumber = requireLong(delta, "sequenceNumber");
        Map<Integer, Map<TrackableProperty, Object>> objectDeltas = decodeObjects(delta.getAsJsonObject("objectDeltas"));
        Map<Integer, Map<TrackableProperty, Object>> newObjects = decodeObjects(delta.getAsJsonObject("newObjects"));
        return new DeltaPacket(sequenceNumber, objectDeltas, newObjects, 0, null);
    }

    private static long requireLong(final JsonObject object, final String field) {
        if (!object.has(field) || !object.get(field).isJsonPrimitive()) {
            throw RustProtocolException.invalidLine(object.toString());
        }
        return object.get(field).getAsLong();
    }

    private static Map<Integer, Map<TrackableProperty, Object>> decodeObjects(final JsonObject objects) {
        Map<Integer, Map<TrackableProperty, Object>> result = new HashMap<>();
        if (objects == null) {
            return result;
        }
        for (Map.Entry<String, JsonElement> entry : objects.entrySet()) {
            int key;
            try {
                key = Integer.parseInt(entry.getKey());
            } catch (NumberFormatException e) {
                continue;
            }
            result.put(key, decodeProperties(entry.getValue().getAsJsonObject()));
        }
        return result;
    }

    private static Map<TrackableProperty, Object> decodeProperties(final JsonObject properties) {
        Map<TrackableProperty, Object> result = new HashMap<>();
        if (properties == null) {
            return result;
        }
        for (Map.Entry<String, JsonElement> entry : properties.entrySet()) {
            if (entry.getValue().isJsonNull()) {
                continue;
            }
            TrackableProperty property;
            try {
                property = TrackableProperty.valueOf(entry.getKey());
            } catch (IllegalArgumentException e) {
                continue;
            }
            try {
                Object value = convertValue(property, entry.getValue());
                if (value != null) {
                    result.put(property, value);
                }
            } catch (RuntimeException e) {
                // Skip unsupported property payloads rather than aborting the whole delta.
            }
        }
        return result;
    }

    private static Object convertValue(final TrackableProperty property, final JsonElement value) {
        if (property == TrackableProperty.Phase && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            try {
                return PhaseType.valueOf(value.getAsString());
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        if (property == TrackableProperty.Zone && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            try {
                return ZoneType.valueOf(value.getAsString());
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        TrackableTypes.TrackableType<?> type = property.getType();
        if (type == TrackableTypes.BooleanType) {
            return value.getAsBoolean();
        }
        if (type == TrackableTypes.IntegerType) {
            return value.getAsInt();
        }
        if (type == TrackableTypes.FloatType) {
            return value.getAsFloat();
        }
        if (type == TrackableTypes.StringType) {
            return value.getAsString();
        }
        if (type == TrackableTypes.CardViewType
                || type == TrackableTypes.PlayerViewType
                || type == TrackableTypes.StackItemViewType) {
            return value.getAsInt();
        }
        if (type == TrackableTypes.CardViewCollectionType
                || type == TrackableTypes.PlayerViewCollectionType
                || type == TrackableTypes.StackItemViewListType) {
            return intList(value);
        }
        if (type == TrackableTypes.IntegerSetType) {
            return intSet(value);
        }
        if (type == TrackableTypes.IntegerMapType) {
            return intMap(value);
        }
        if (type == TrackableTypes.StringListType) {
            return stringList(value);
        }
        if (type == TrackableTypes.StringSetType) {
            return stringSet(value);
        }
        if (type == TrackableTypes.StringMapType) {
            return stringMap(value);
        }
        if (type == TrackableTypes.ManaMapType) {
            return manaMap(value);
        }
        return null;
    }

    private static List<Integer> intList(final JsonElement value) {
        List<Integer> result = new ArrayList<>();
        if (value.isJsonArray()) {
            for (JsonElement element : value.getAsJsonArray()) {
                if (element.isJsonPrimitive()) {
                    result.add(element.getAsInt());
                }
            }
        }
        return result;
    }

    private static Set<Integer> intSet(final JsonElement value) {
        return new LinkedHashSet<>(intList(value));
    }

    private static Map<Integer, Integer> intMap(final JsonElement value) {
        Map<Integer, Integer> result = new HashMap<>();
        if (value.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) {
                try {
                    result.put(Integer.parseInt(entry.getKey()), entry.getValue().getAsInt());
                } catch (NumberFormatException e) {
                    // Ignore malformed integer keys.
                }
            }
        }
        return result;
    }

    private static List<String> stringList(final JsonElement value) {
        List<String> result = new ArrayList<>();
        if (value.isJsonArray()) {
            for (JsonElement element : value.getAsJsonArray()) {
                if (element.isJsonPrimitive()) {
                    result.add(element.getAsString());
                }
            }
        }
        return result;
    }

    private static Set<String> stringSet(final JsonElement value) {
        return new LinkedHashSet<>(stringList(value));
    }

    private static Map<String, String> stringMap(final JsonElement value) {
        Map<String, String> result = new HashMap<>();
        if (value.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) {
                if (entry.getValue().isJsonPrimitive()) {
                    result.put(entry.getKey(), entry.getValue().getAsString());
                }
            }
        }
        return result;
    }

    private static Map<Byte, Integer> manaMap(final JsonElement value) {
        Map<Byte, Integer> result = new HashMap<>();
        if (value.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) {
                try {
                    result.put(Byte.parseByte(entry.getKey()), entry.getValue().getAsInt());
                } catch (NumberFormatException e) {
                    // Ignore malformed byte keys.
                }
            }
        }
        return result;
    }
}
