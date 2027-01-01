package forge.gamemodes.match;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.primitives.Ints;
import org.apache.commons.lang3.EnumUtils;
import org.apache.commons.lang3.StringUtils;

import forge.LobbyPlayer;
import forge.ai.AIOption;
import forge.deck.Deck;
import forge.deck.DeckFormat;
import forge.deck.FormatChoices;
import forge.game.GameFormat;
import forge.game.GameType;
import forge.game.GameView;
import forge.game.IHasGameType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.gamemodes.net.event.UpdateLobbyPlayerEvent;
import forge.gamemodes.net.rust.RustDeckSpec;
import forge.gamemodes.net.rust.RustGameLauncher;
import forge.gamemodes.net.rust.RustJsonLines;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.gui.util.SOptionPane;
import forge.interfaces.IGameController;
import forge.interfaces.IUpdateable;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.localinstance.properties.IPreferences;
import forge.model.FModel;
import forge.player.GamePlayerUtil;
import forge.util.Localizer;
import forge.util.NameGenerator;

import java.io.IOException;
import java.io.Serializable;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public abstract class GameLobby implements IHasGameType {
    private final static int MAX_PLAYERS = 8;
    private static final char SETUP_SEPARATOR = '|';
    private static final String SETUP_VARIANTS = "variants:";
    private static final String SETUP_FORMAT = "format:";

    private GameLobbyData data = new GameLobbyData();
    private GameType currentGameType = GameType.Constructed;

    private IUpdateable listener;

    private HostedMatch hostedMatch;
    private final HashMap<LobbySlot, IGameController> gameControllers = Maps.newHashMap();

    public boolean isAllowNetworking() {
        return true;
    }

    public final boolean isMatchActive() {
        return hostedMatch != null && hostedMatch.isMatchOver() == false;
    }

    public HostedMatch getHostedMatch() {
        return hostedMatch;
    }

    public void setListener(final IUpdateable listener) {
        this.listener = listener;
    }

    public GameLobbyData getData() {
        return data;
    }
    public void setData(final GameLobbyData data) {
        this.data = data;
        updateView(true);
    }

    public GameType getGameType() {
        return currentGameType;
    }
    public void setGameType(final GameType type) {
        currentGameType = type;
    }

    public boolean hasAnyVariant() {
        return !data.appliedVariants.isEmpty();
    }

    public boolean hasVariant(final GameType variant) {
        return data.appliedVariants.contains(variant);
    }

    /** The format every deck must be legal in, or null when the lobby sets none. */
    public GameFormat getFormat() {
        final String name = data.getFormatName();
        return name == null ? null : FModel.getFormats().get(name);
    }
    private void setFormat(final GameFormat format) {
        final String name = format == null || format == GameFormat.NoFormat ? null : format.getName();
        if (!Objects.equals(name, data.getFormatName())) {
            data.setFormatName(name);
            updateView(true);
        }
    }

    /** The Format dropdown entry the applied variants and format select: a GameType or a GameFormat. */
    public Object getFormatChoice() {
        for (final GameType type : FormatChoices.COMMANDER_GAME_TYPES) {
            if (hasVariant(type)) {
                return type;
            }
        }
        final GameFormat format = getFormat();
        return format == null ? GameType.Constructed : format;
    }

    public void setFormatChoice(final Object choice) {
        if (choice instanceof GameType type && type != GameType.Constructed) {
            setFormat(null);
            applyVariant(type);
            return;
        }
        for (final GameType type : FormatChoices.COMMANDER_GAME_TYPES) {
            removeVariant(type);
        }
        setFormat(choice instanceof GameFormat format ? format : null);
    }

    /**
     * Saves the applied variants and format for {@link #restoreSetup()} to apply in a later lobby.
     * Does nothing in a joined lobby, whose screens copy the host's setup into their controls.
     */
    public void saveSetup() {
        if (!hasControl()) {
            return;
        }
        final StringJoiner variants = new StringJoiner(",");
        for (final GameType variant : data.appliedVariants) {
            variants.add(variant.name());
        }
        String setup = SETUP_VARIANTS + variants;
        final String format = data.getFormatName();
        if (format != null) {
            try {
                // Custom format names may hold '=', which the preferences file splits each line on
                setup += SETUP_SEPARATOR + SETUP_FORMAT + URLEncoder.encode(format, "UTF-8");
            } catch (final UnsupportedEncodingException e) {
                throw new IllegalStateException(e);
            }
        }
        FModel.getPreferences().setPref(FPref.UI_LOBBY_SETUP, setup);
        FModel.getPreferences().save();
    }

    /**
     * Applies the variants and format that {@link #saveSetup()} saved. Any the lobby no longer offers are skipped,
     * for example an archived format once archived formats are turned off.
     */
    public void restoreSetup() {
        final List<Object> choices = FormatChoices.get();
        for (final String field : StringUtils.split(FModel.getPreferences().getPref(FPref.UI_LOBBY_SETUP), SETUP_SEPARATOR)) {
            if (field.startsWith(SETUP_VARIANTS)) {
                for (final String name : StringUtils.split(field.substring(SETUP_VARIANTS.length()), ',')) {
                    final GameType variant = EnumUtils.getEnum(GameType.class, name);
                    if (variant != null && (choices.contains(variant) || FormatChoices.VARIANTS.contains(variant))) {
                        applyVariant(variant);
                    }
                }
            } else if (field.startsWith(SETUP_FORMAT)) {
                final GameFormat format;
                try {
                    format = FModel.getFormats().get(URLDecoder.decode(field.substring(SETUP_FORMAT.length()), "UTF-8"));
                } catch (final UnsupportedEncodingException | IllegalArgumentException e) {
                    // A hand-edited value can hold a broken escape
                    continue;
                }
                if (choices.contains(format)
                        || choices.contains(FormatChoices.ARCHIVED) && FormatChoices.getArchivedChoices().contains(format)) {
                    setFormat(format);
                }
            }
        }
    }

    public int getNumberOfSlots() {
        return data.slots.size();
    }
    public LobbySlot getSlot(final int index) {
        if (index < 0 || index >= getNumberOfSlots()) {
            return null;
        }
        return data.slots.get(index);
    }

    /** First non-OPEN slot that isn't ready, or null if every filled slot is ready. */
    public LobbySlot findFirstUnreadySlot() {
        for (int i = 0; i < getNumberOfSlots(); i++) {
            LobbySlot slot = getSlot(i);
            if (slot == null || slot.getType() == LobbySlotType.OPEN) continue;
            if (!slot.isReady()) return slot;
        }
        return null;
    }
    public void applyToSlot(final int index, final UpdateLobbyPlayerEvent event) {
        final LobbySlot slot = getSlot(index);
        if (slot == null || event == null) {
            throw new NullPointerException();
        }

        final boolean changed = slot.apply(event);

        if (event.getType() != null) {
            //refresh decklist for slot
            listener.update(index, event.getType());
        }

        if (changed) {
            updateView(false);
        }
    }

    public IGameController getController(final int index) {
        return gameControllers.get(getSlot(index));
    }
    public GameView getGameView() {
        return hostedMatch.getGameView();
    }

    public abstract boolean hasControl();
    public abstract boolean mayEdit(int index);
    public abstract boolean mayControl(int index);
    public abstract boolean mayRemove(int index);
    protected abstract IGuiGame getGui(int index);
    protected abstract void onGameStarted();

    /** Largest number of slots this lobby may hold. Subclasses may narrow it. */
    public int getSlotLimit() {
        return MAX_PLAYERS;
    }
    public void addSlot() {
        final int newIndex = getNumberOfSlots();
        final LobbySlotType type = isAllowNetworking() ? LobbySlotType.OPEN : LobbySlotType.AI;
        addSlot(new LobbySlot(type, null, newIndex, !isAllowNetworking(), Collections.emptySet()));
    }
    protected final void addSlot(final LobbySlot slot) {
        if (slot == null) {
            throw new NullPointerException();
        }
        if (data.slots.size() >= getSlotLimit()) {
            return;
        }

        data.slots.add(slot);
        if (StringUtils.isEmpty(slot.getName()) && slot.getType() != LobbySlotType.OPEN) {
            slot.setName(randomName());
        }
        updateView(true);
    }
    private String randomName() {
        final List<String> names = Lists.newArrayListWithCapacity(MAX_PLAYERS);
        for (final LobbySlot slot : data.slots) {
            names.add(slot.getName());
        }
        return NameGenerator.getRandomName("Any", "Any", names);
    }
    protected final static String localName() {
        return FModel.getPreferences().getPref(FPref.PLAYER_NAME);
    }
    protected final static int[] localSleeveIndices() {
        return localIndices(FPref.UI_SLEEVES);
    }
    /** Falls back to the seat's own index, as {@link #addSlot()} does, where a stored value is missing or invalid. */
    private static int[] localIndices(final FPref pref) {
        final String[] stored = FModel.getPreferences().getPref(pref).split(",");
        final int[] result = new int[stored.length];
        for (int i = 0; i < stored.length; i++) {
            final Integer val = Ints.tryParse(stored[i]);
            result[i] = val == null || val < 0 ? i : val;
        }
        return result;
    }

    public void removeSlot(final int index) {
        if (index < 0 || index >= data.slots.size()) {
            return;
        }

        data.slots.remove(index);
        updateView(false);
    }

    public void applyVariant(final GameType variant) {
        setGameType(variant);
        data.appliedVariants.add(variant);
        updateView(true);
    }

    public void removeVariant(final GameType variant) {
        final boolean changed = data.appliedVariants.remove(variant);
        if (!changed) {
            return;
        }

        if (variant == currentGameType) {
            if (hasVariant(GameType.Commander)) {
                currentGameType = GameType.Commander;
            } else {
                currentGameType = GameType.Constructed;
            }
        }
        updateView(true);
    }

    public void clearVariants() {
        data.appliedVariants.clear();
    }

    public Iterable<GameType> getAppliedVariants() {
        return data.appliedVariants;
    }

    protected void updateView(final boolean fullUpdate) {
        if (listener != null) {
            listener.update(fullUpdate);
        }
    }

    /** Formats one "name: problem" line, indenting any card list the problem appends. */
    private static String legalityProblemEntry(final String name, final String problem) {
        return name + ": " + problem.replace("\n", "\n    ");
    }

    /** Lists every illegal deck in one warning and offers to ignore it. Returns true if the user chose to continue anyway. */
    private static boolean confirmIgnoreDeckLegality(final List<String> problems) {
        final Localizer localizer = Localizer.getInstance();
        final StringBuilder message = new StringBuilder(localizer.getMessage("lblDecksNotLegal"));
        message.append('\n');
        for (final String problem : problems) {
            message.append('\n').append(problem);
        }
        return SOptionPane.showConfirmDialog(message.toString(), localizer.getMessage("lblInvalidDeck"),
                localizer.getMessage("lblIgnore"), localizer.getMessage("lblCancel"), false);
    }

    /** Returns a runnable to start a match with the applied variants if allowed. */
    public Runnable startGame() {
        final List<LobbySlot> activeSlots = Lists.newArrayListWithCapacity(getNumberOfSlots());
        for (final LobbySlot slot : data.slots) {
            if (slot.getType() != LobbySlotType.OPEN) {
                activeSlots.add(slot);
            }
        }

        if (activeSlots.size() < 2) {
            SOptionPane.showMessageDialog(Localizer.getInstance().getMessage("lblRequiredLeastTwoPlayerStartGame"));
            return null;
        }

        if (useRustBackend()) {
            return startRustMatch(activeSlots);
        }

        final Set<GameType> variantTypes = data.appliedVariants;

        final boolean isCommanderMatch = !variantTypes.isEmpty() && variantTypes.contains(GameType.Commander);

        for (final LobbySlot slot : activeSlots) {
            if (!slot.isReady()) {
                SOptionPane.showMessageDialog(Localizer.getInstance().getMessage("lblPlayerIsNotReady", slot.getName()));
                return null;
            }
            if (slot.getDeck() == null) {
                SOptionPane.showMessageDialog(Localizer.getInstance().getMessage("lblPleaseSpecifyPlayerDeck", slot.getName()));
                return null;
            }
        }

        final boolean checkLegality = FModel.getPreferences().getPrefBoolean(FPref.ENFORCE_DECK_LEGALITY);
        final List<String> legalityProblems = new ArrayList<>();

        //Commander deck replaces regular deck and is checked later
        if (checkLegality && !isCommanderMatch) {
            final DeckFormat deckFormat = GameType.Constructed.getDeckFormat();
            for (final LobbySlot slot : activeSlots) {
                final String name = slot.getName();
                final String errMsg = deckFormat.getDeckConformanceProblem(slot.getDeck());
                if (null != errMsg) {
                    legalityProblems.add(legalityProblemEntry(name, errMsg));
                }
            }
        }

        final GameFormat format = getFormat();
        if (checkLegality && format != null) {
            for (final LobbySlot slot : activeSlots) {
                final String errMsg = format.getDeckConformanceProblem(slot.getDeck());
                if (errMsg != null) {
                    legalityProblems.add(legalityProblemEntry(slot.getName(),
                            Localizer.getInstance().getMessage("lblNotLegalInFormat", format.getName(), errMsg)));
                }
            }
        }

        final List<RegisteredPlayer> players = new ArrayList<>();
        final Map<RegisteredPlayer, IGuiGame> guis = Maps.newHashMap();
        final Map<RegisteredPlayer, LobbySlot> playerToSlot = Maps.newHashMap();
        boolean hasNameBeenSet = false;
        for (final LobbySlot slot : activeSlots) {
            final IGuiGame gui = getGui(data.slots.indexOf(slot));
            final String name = slot.getName();
            final int sleeve = slot.getSleeveIndex();
            final Set<AIOption> aiOptions = slot.getAiOptions(); // TODO: could AiOptions carry the choice of which AI is selected to play against?

            final boolean isAI = slot.getType() == LobbySlotType.AI;
            final LobbyPlayer lobbyPlayer;
            if (isAI) {
                String aiProfileOverride = slot.getAiProfile();
                lobbyPlayer = GamePlayerUtil.createAiPlayer(name, sleeve, aiOptions, aiProfileOverride);
            } else {
                boolean setNameNow = false;
                if (!hasNameBeenSet && slot.getType() == LobbySlotType.LOCAL) {
                    setNameNow = true;
                    hasNameBeenSet = true;
                }
                lobbyPlayer = GamePlayerUtil.getGuiPlayer(name, sleeve, setNameNow);
            }
            final Deck slotDeck = slot.getDeck();
            lobbyPlayer.setSleeveArtKey(slotDeck == null ? "" : slotDeck.getSleeveArtKey());
            lobbyPlayer.setSleeveArtOffset(slotDeck == null ? Deck.DEFAULT_SLEEVE_OFFSET : slotDeck.getSleeveArtOffset());

            final Deck deck = slot.getDeck();

            RegisteredPlayer rp;
            if (variantTypes.isEmpty()) {
                rp = new RegisteredPlayer(deck);
            } else {
                if (isCommanderMatch && checkLegality) {
                    final String errMsg = GameType.Commander.getDeckFormat().getDeckConformanceProblem(deck);
                    if (errMsg != null) {
                        legalityProblems.add(legalityProblemEntry(name, errMsg));
                    }
                }

                rp = RegisteredPlayer.forVariants(variantTypes, deck);
            }

            players.add(rp.setPlayer(lobbyPlayer));

            if (!isAI) {
                guis.put(rp, gui);
            }
            playerToSlot.put(rp, slot);
        }

        if (!legalityProblems.isEmpty() && !confirmIgnoreDeckLegality(legalityProblems)) {
            return null;
        }

        //if above checks succeed, return runnable that can be used to finish starting game
        final GameType baseGameType = GameType.Constructed;
        return () -> {
            hostedMatch = GuiBase.getInterface().hostMatch();
            hostedMatch.setOnMatchOver(this::onMatchOver);
            hostedMatch.startMatch(baseGameType, variantTypes, players, guis);

            for (final Player p : hostedMatch.getGame().getPlayers()) {
                final LobbySlot slot = playerToSlot.get(p.getRegisteredPlayer());
                if (p.getController() instanceof IGameController controller) {
                    gameControllers.put(slot, controller);
                }
            }

            hostedMatch.gameControllers = gameControllers;

            onGameStarted();
        };
    }

    private boolean useRustBackend() {
        return FModel.getPreferences().getPrefBoolean(FPref.RUST_BACKEND_ENABLED);
    }

    /** Builds a runnable that connects to the Rust server and plays a 2-4 player human vs AI Commander match there. */
    private Runnable startRustMatch(final List<LobbySlot> activeSlots) {
        LobbySlot humanSlot = null;
        int localCount = 0;
        final List<LobbySlot> aiSlots = new ArrayList<>();
        for (final LobbySlot slot : activeSlots) {
            if (slot.getType() == LobbySlotType.LOCAL) {
                humanSlot = slot;
                localCount++;
            } else if (slot.getType() == LobbySlotType.AI) {
                aiSlots.add(slot);
            }
        }
        if (localCount != 1 || aiSlots.isEmpty() || activeSlots.size() > 4
                || activeSlots.size() != localCount + aiSlots.size()) {
            SOptionPane.showMessageDialog(
                    "The Rust backend currently supports 1 human player and 1 to 3 AI opponents (2-4 players total).",
                    "Rust Backend");
            return null;
        }
        if (humanSlot.getDeck() == null) {
            SOptionPane.showMessageDialog(Localizer.getInstance().getMessage("lblPleaseSpecifyPlayerDeck", humanSlot.getName()));
            return null;
        }
        for (final LobbySlot aiSlot : aiSlots) {
            if (aiSlot.getDeck() == null) {
                SOptionPane.showMessageDialog(Localizer.getInstance().getMessage("lblPleaseSpecifyPlayerDeck", aiSlot.getName()));
                return null;
            }
        }

        final IGuiGame gui = getGui(data.slots.indexOf(humanSlot));
        final List<String> deckSpecs = new ArrayList<>(activeSlots.size());
        final List<RustJsonLines.PlayerSpec> players = new ArrayList<>(activeSlots.size());
        deckSpecs.add(RustDeckSpec.toDeckSpec(humanSlot.getDeck(), humanSlot.getName()));
        players.add(new RustJsonLines.PlayerSpec(humanSlot.getName(), "human"));
        for (final LobbySlot aiSlot : aiSlots) {
            deckSpecs.add(RustDeckSpec.toDeckSpec(aiSlot.getDeck(), aiSlot.getName()));
            players.add(new RustJsonLines.PlayerSpec(aiSlot.getName(), "ai"));
        }
        final IPreferences prefs = FModel.getPreferences();
        final String host = prefs.getPref(FPref.RUST_SERVER_HOST);
        final int port = prefs.getPrefInt(FPref.RUST_SERVER_PORT);

        return () -> {
            try {
                final RustGameLauncher launcher = RustGameLauncher.connect(gui, host, port, this::onMatchOver);
                launcher.start(ThreadLocalRandom.current().nextLong(), deckSpecs, players);
                onGameStarted();
            } catch (final IOException e) {
                SOptionPane.showErrorDialog("Could not connect to the Rust backend at " + host + ":" + port, "Rust Backend");
            }
        };
    }

    protected void onMatchOver() {
        hostedMatch = null;
        gameControllers.clear();
        updateView(true);
    }

    public final static class GameLobbyData implements Serializable {
        private static final long serialVersionUID = 9184758307999646864L;

        private final Set<GameType> appliedVariants = EnumSet.noneOf(GameType.class);
        private final List<LobbySlot> slots = Lists.newArrayList();
        private String activeEventId;
        private boolean activeConformance;
        private String formatName;

        @Override
        public String toString() {
            final long ready = slots.stream().filter(LobbySlot::isReady).count();
            return slots.size() + " slots, " + ready + " ready" + (appliedVariants.isEmpty() ? "" : ", " + appliedVariants);
        }

        public GameLobbyData() {
        }

        public String getActiveEventId() {
            return activeEventId;
        }
        public void setActiveEventId(final String id) {
            this.activeEventId = id;
        }
        public boolean isActiveConformance() {
            return activeConformance;
        }
        public void setActiveConformance(final boolean conformance) {
            this.activeConformance = conformance;
        }
        public String getFormatName() {
            return formatName;
        }
        public void setFormatName(final String name) {
            this.formatName = name;
        }
    }
}
