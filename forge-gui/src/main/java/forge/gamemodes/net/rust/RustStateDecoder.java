package forge.gamemodes.net.rust;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.card.CardStateName;
import forge.card.CardType;
import forge.card.mana.ManaCost;
import forge.game.card.CounterType;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordCollectionView;
import forge.game.keyword.KeywordView;
import forge.game.phase.PhaseType;
import forge.game.zone.ZoneType;
import forge.gamemodes.net.DeltaPacket;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableTypes;
import forge.trackable.Tracker;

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
        return decodeSnapshot(snapshot, null);
    }

    /**
     * Decodes a snapshot into a {@link DeltaPacket}. When a {@link Tracker} is
     * supplied, objects that are already tracked go into {@code objectDeltas}
     * rather than {@code newObjects}, avoiding {@code createObjectOnly} clearing
     * {@code GameView}/{@code PlayerView} metadata or reallocating every
     * {@code CardView} on each turn.
     */
    static DeltaPacket decodeSnapshot(final JsonObject snapshot, final Tracker tracker) {
        Map<Integer, Map<TrackableProperty, Object>> decoded = decodeObjects(snapshot.getAsJsonObject("objects"));
        long sequenceNumber = requireLong(snapshot, "sequenceNumber");
        if (tracker == null) {
            for (Map.Entry<Integer, Map<TrackableProperty, Object>> entry : decoded.entrySet()) {
                applyNewObjectDefaults(entry.getKey(), entry.getValue());
            }
            return new DeltaPacket(sequenceNumber, null, decoded, 0, null);
        }
        Map<Integer, Map<TrackableProperty, Object>> objectDeltas = new HashMap<>();
        Map<Integer, Map<TrackableProperty, Object>> newObjects = new HashMap<>();
        for (Map.Entry<Integer, Map<TrackableProperty, Object>> entry : decoded.entrySet()) {
            int deltaKey = entry.getKey();
            Map<TrackableProperty, Object> props = entry.getValue();
            if (isAlreadyTracked(tracker, deltaKey)) {
                if (DeltaPacket.getTypeFromDeltaKey(deltaKey) == DeltaPacket.TYPE_CARD_VIEW) {
                    Object zone = props.get(TrackableProperty.Zone);
                    if (zone != null && zone != ZoneType.Battlefield) {
                        props.putIfAbsent(TrackableProperty.Tapped, false);
                        props.putIfAbsent(TrackableProperty.Attacking, false);
                        props.putIfAbsent(TrackableProperty.Blocking, false);
                    }
                }
                objectDeltas.put(deltaKey, props);
            } else {
                applyNewObjectDefaults(deltaKey, props);
                newObjects.put(deltaKey, props);
            }
        }
        return new DeltaPacket(sequenceNumber, objectDeltas, newObjects, 0, null);
    }

    /**
     * Fills in properties the Swing UI painters assume are non-null on newly
     * created objects. {@code TargetingOverlay.assembleStackArrows} iterates
     * {@code StackItemView.getTargetCards()}/{@code getTargetPlayers()} and
     * {@code VStack} unboxes {@code isOptionalTrigger()}, so a minimal wire
     * object missing those fields would NPE on the EDT. Defaults apply only to
     * objects entering {@code newObjects}; deltas for already-tracked objects
     * must never overwrite real values with empty defaults.
     */
    private static void applyNewObjectDefaults(final int deltaKey, final Map<TrackableProperty, Object> props) {
        switch (DeltaPacket.getTypeFromDeltaKey(deltaKey)) {
            case DeltaPacket.TYPE_STACK_ITEM_VIEW -> {
                props.putIfAbsent(TrackableProperty.TargetCards, List.of());
                props.putIfAbsent(TrackableProperty.TargetPlayers, List.of());
                props.putIfAbsent(TrackableProperty.TargetStackItems, List.of());
                props.putIfAbsent(TrackableProperty.OptionalCosts, "");
                props.putIfAbsent(TrackableProperty.OptionalTrigger, false);
            }
            case DeltaPacket.TYPE_CARD_VIEW -> {
                props.putIfAbsent(TrackableProperty.AttachedCards, List.of());
                // A fresh CardView starts untapped, unattacked, and unblocked. Defaulting
                // the face state here also keeps re-emitted snapshots diffable: the
                // snapshot path stamps Tapped/Attacking/Blocking=false onto tracked cards
                // that are off the battlefield, and new-object baselines must carry the
                // same keys or every resnapshot would read as a change.
                props.putIfAbsent(TrackableProperty.Tapped, false);
                props.putIfAbsent(TrackableProperty.Attacking, false);
                props.putIfAbsent(TrackableProperty.Blocking, false);
            }
            case DeltaPacket.TYPE_PLAYER_VIEW -> {
                for (final ZoneType zone : ZoneType.values()) {
                    final TrackableProperty prop = zone.getTrackableProperty();
                    if (prop != null) {
                        props.putIfAbsent(prop, List.of());
                    }
                }
            }
            default -> {
            }
        }
    }

    private static boolean isAlreadyTracked(final Tracker tracker, final int deltaKey) {
        int objectType = DeltaPacket.getTypeFromDeltaKey(deltaKey);
        int objectId = DeltaPacket.getIdFromDeltaKey(deltaKey);
        return switch (objectType) {
            case DeltaPacket.TYPE_GAME_VIEW -> true;
            case DeltaPacket.TYPE_PLAYER_VIEW -> tracker.hasObj(TrackableTypes.PlayerViewType, objectId);
            case DeltaPacket.TYPE_CARD_VIEW -> tracker.hasObj(TrackableTypes.CardViewType, objectId);
            case DeltaPacket.TYPE_STACK_ITEM_VIEW -> tracker.hasObj(TrackableTypes.StackItemViewType, objectId);
            case DeltaPacket.TYPE_CSV -> {
                int cardId = objectId / 16;
                int stateOrdinal = objectId % 16;
                yield stateOrdinal == CardStateName.Original.ordinal()
                        && tracker.hasObj(TrackableTypes.CardViewType, cardId);
            }
            default -> false;
        };
    }

    static DeltaPacket decodeDelta(final JsonObject delta) {
        long sequenceNumber = requireLong(delta, "sequenceNumber");
        Map<Integer, Map<TrackableProperty, Object>> objectDeltas = decodeObjects(delta.getAsJsonObject("objectDeltas"));
        Map<Integer, Map<TrackableProperty, Object>> newObjects = decodeObjects(delta.getAsJsonObject("newObjects"));
        for (Map.Entry<Integer, Map<TrackableProperty, Object>> entry : newObjects.entrySet()) {
            applyNewObjectDefaults(entry.getKey(), entry.getValue());
        }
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

    static PhaseType parsePhaseType(final String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return PhaseType.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            // Fall through to PascalCase names emitted by forge-server.
        }
        return switch (raw) {
            case "Untap" -> PhaseType.UNTAP;
            case "Upkeep" -> PhaseType.UPKEEP;
            case "Draw" -> PhaseType.DRAW;
            case "Main1" -> PhaseType.MAIN1;
            case "BeginCombat" -> PhaseType.COMBAT_BEGIN;
            case "DeclareAttackers" -> PhaseType.COMBAT_DECLARE_ATTACKERS;
            case "DeclareBlockers" -> PhaseType.COMBAT_DECLARE_BLOCKERS;
            case "FirstStrikeDamage" -> PhaseType.COMBAT_FIRST_STRIKE_DAMAGE;
            case "CombatDamage" -> PhaseType.COMBAT_DAMAGE;
            case "EndCombat" -> PhaseType.COMBAT_END;
            case "Main2" -> PhaseType.MAIN2;
            case "End", "EndOfTurn" -> PhaseType.END_OF_TURN;
            case "Cleanup" -> PhaseType.CLEANUP;
            default -> {
                try {
                    yield PhaseType.smartValueOf(raw);
                } catch (IllegalArgumentException e) {
                    yield null;
                }
            }
        };
    }

    static ManaCost parseManaCost(final String raw) {
        if (raw == null) {
            return ManaCost.NO_COST;
        }
        final String trimmed = raw.trim();
        if (trimmed.isEmpty() || "no cost".equalsIgnoreCase(trimmed)) {
            return ManaCost.NO_COST;
        }
        final String normalized = trimmed.contains("{")
                ? trimmed.replace("}{", " ").replace("{", "").replace("}", "").trim()
                : trimmed;
        if (normalized.isEmpty()) {
            return ManaCost.NO_COST;
        }
        return new ManaCost(normalized);
    }

    private static Object convertValue(final TrackableProperty property, final JsonElement value) {
        if (property == TrackableProperty.Phase && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            return parsePhaseType(value.getAsString());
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
        if (type == TrackableTypes.CardTypeViewType && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String rawType = value.getAsString();
            return rawType.isEmpty() ? CardType.EMPTY : CardType.parse(rawType, false);
        }
        if (type == TrackableTypes.ManaCostType && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            return parseManaCost(value.getAsString());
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
        if (type == TrackableTypes.CombatViewType) {
            return combatData(value);
        }
        if (type == TrackableTypes.CounterMapType) {
            return counterMap(value);
        }
        if (type == TrackableTypes.GameEntityViewType) {
            return gameEntityRef(value);
        }
        if (type == TrackableTypes.KeywordCollectionViewType) {
            return keywordCollection(value);
        }
        return null;
    }

    /**
     * Decodes the Counters property payload ({counterName: count}, e.g. P1P1 /
     * M1M1 / LOYALTY / POISON) into the Guava multiset the tracker stores.
     * Unknown names resolve through {@link CounterType#getType(String)} (custom
     * counters); non-positive counts are skipped.
     */
    private static Multiset<CounterType> counterMap(final JsonElement value) {
        HashMultiset<CounterType> result = HashMultiset.create();
        if (value.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) {
                CounterType counterType = CounterType.getType(entry.getKey());
                if (counterType == null || !entry.getValue().isJsonPrimitive()) {
                    continue;
                }
                int count = entry.getValue().getAsInt();
                if (count > 0) {
                    result.add(counterType, count);
                }
            }
        }
        return result;
    }

    /**
     * Decodes an {@code [typeMarker, id]} entity reference (0=CardView,
     * 1=PlayerView) into the int[] form {@code resolveFromNetwork} expects for
     * GameEntityViewType properties such as EntityAttachedTo; malformed refs
     * are skipped (null) rather than stored bogus.
     *
     * <p>An empty array means the server explicitly detached the entity
     * ({@code EntityAttachedTo: []} in view_props.rs); it decodes to the
     * {@code -1} id sentinel so {@code resolveFromNetwork} resolves to
     * {@code null} and the stale host link clears instead of surviving the
     * delta (null would be skipped by the property-apply path).
     */
    private static int[] gameEntityRef(final JsonElement value) {
        if (value.isJsonArray()) {
            JsonArray array = value.getAsJsonArray();
            if (array.isEmpty()) {
                return new int[]{0, -1};
            }
            List<Integer> pair = intList(value);
            if (pair.size() == 2) {
                return new int[]{pair.get(0), pair.get(1)};
            }
        }
        return null;
    }

    /**
     * Decodes the Keywords payload (array of keyword strings, e.g. printed
     * keywords plus continuous grants) into the KeywordCollectionView the
     * tracker stores, resolving each string through {@link Keyword#getInstance}.
     */
    private static KeywordCollectionView keywordCollection(final JsonElement value) {
        List<String> keywords = stringList(value);
        if (keywords.isEmpty()) {
            return KeywordCollectionView.EMPTY;
        }
        List<KeywordView> views = new ArrayList<>(keywords.size());
        for (String keyword : keywords) {
            views.add(Keyword.getInstance(keyword).getView());
        }
        return new KeywordCollectionView(views);
    }

    /**
     * Decodes the CombatView property payload (one band per declared attacker,
     * in the {@link DeltaPacket.CombatData} wire shape) into a CombatData that
     * {@code AbstractGuiGame.resolveFromNetwork} turns back into a CombatView.
     */
    private static DeltaPacket.CombatData combatData(final JsonElement value) {
        List<List<Integer>> bandAttackerIds = new ArrayList<>();
        List<int[]> bandDefenderRefs = new ArrayList<>();
        List<List<Integer>> bandBlockerIds = new ArrayList<>();
        List<List<Integer>> bandPlannedBlockerIds = new ArrayList<>();
        if (value.isJsonObject()) {
            JsonObject combat = value.getAsJsonObject();
            for (JsonElement band : jsonArray(combat, "bandAttackerIds")) {
                bandAttackerIds.add(intList(band));
            }
            for (JsonElement ref : jsonArray(combat, "bandDefenderRefs")) {
                List<Integer> pair = intList(ref);
                // {typeMarker, id}: 0=CardView, 1=PlayerView. Malformed refs fall
                // back to the <Nothing> placeholder (id -1) the native decoder uses.
                bandDefenderRefs.add(pair.size() == 2
                        ? new int[]{pair.get(0), pair.get(1)}
                        : new int[]{1, -1});
            }
            for (JsonElement band : jsonArray(combat, "bandBlockerIds")) {
                bandBlockerIds.add(band.isJsonArray() ? intList(band) : null);
            }
            for (JsonElement band : jsonArray(combat, "bandPlannedBlockerIds")) {
                bandPlannedBlockerIds.add(band.isJsonArray() ? intList(band) : null);
            }
        }
        return new DeltaPacket.CombatData(bandAttackerIds, bandDefenderRefs, bandBlockerIds, bandPlannedBlockerIds);
    }

    private static Iterable<JsonElement> jsonArray(final JsonObject object, final String field) {
        JsonElement array = object.get(field);
        if (array != null && array.isJsonArray()) {
            return array.getAsJsonArray();
        }
        return List.of();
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
