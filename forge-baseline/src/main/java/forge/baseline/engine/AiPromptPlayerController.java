package forge.baseline.engine;

import forge.LobbyPlayer;
import forge.ai.PlayerControllerAi;
import forge.baseline.state.BaselinePrompt;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityView;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/**
 * Non-interactive controller for an AI seat that still surfaces its
 * pass-priority decisions as {@link BaselinePrompt snapshots} (the parity
 * boundary). Unlike {@link ScriptedPlayerController} it does not block on a fed
 * action: after emitting the prompt snapshot it answers the decision with the
 * inherited {@link PlayerControllerAi} logic (the real, seeded AI). Every other
 * decision is inherited from {@link PlayerControllerAi} unchanged.
 *
 * <p>This is the Phase 36.4 seam that lets the Java half of the parity harness
 * run a full AI-vs-AI match (no scripted policy) and emit one comparable prompt
 * boundary per pass-priority decision, exactly like the scripted half does.
 */
public class AiPromptPlayerController extends PlayerControllerAi {

    /** The zones whose cards can be played at a pass-priority decision. */
    private static final List<ZoneType> PLAYABLE_ZONES = List.of(
            ZoneType.Hand, ZoneType.Battlefield, ZoneType.Command, ZoneType.Graveyard, ZoneType.Exile);

    private final BaselineEngine engine;

    public AiPromptPlayerController(Game game, Player player, LobbyPlayer lobbyPlayer, BaselineEngine engine) {
        super(game, player, lobbyPlayer);
        this.engine = engine;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        // Emit the prompt snapshot BEFORE the decision so the recorded state is
        // the pre-decision state of the Java priority check. The Rust engine
        // must mirror this by making its AI decision after the prompt state has
        // been recorded.
        List<SpellAbility> candidates = collectPlayableAbilities();
        engine.emitPromptSnapshot(buildPassPriorityPrompt(candidates));
        // Answer with the real AI's decision (deterministic given the seed),
        // not a fed action. This is what makes the seat a full AI seat.
        return super.chooseSpellAbilityToPlay();
    }

    /**
     * The legal candidates of the pass-priority prompt: every currently
     * playable ability of the player, in canonical order (zone, then card id,
     * then ability id) so the prompt state is deterministic for a fixed game
     * state. Mirrors {@code ScriptedPlayerController.collectPlayableAbilities}.
     */
    private List<SpellAbility> collectPlayableAbilities() {
        List<SpellAbility> candidates = new ArrayList<>();
        for (ZoneType zone : PLAYABLE_ZONES) {
            List<Card> cards = new ArrayList<>(getPlayer().getCardsIn(zone));
            cards.sort(Comparator.comparingInt(Card::getId));
            for (Card card : cards) {
                List<SpellAbility> abilities = card.getAllPossibleAbilities(getPlayer(), true);
                abilities.sort(Comparator.comparingInt(SpellAbility::getId));
                candidates.addAll(abilities);
            }
        }
        return candidates;
    }

    private BaselinePrompt buildPassPriorityPrompt(List<SpellAbility> candidates) {
        List<SpellAbilityView> abilityCandidates = new ArrayList<>(candidates.size());
        TreeMap<Integer, CardView> cardCandidates = new TreeMap<>();
        for (SpellAbility sa : candidates) {
            abilityCandidates.add(SpellAbilityView.get(sa));
            Card host = sa.getHostCard();
            if (host != null) {
                cardCandidates.putIfAbsent(host.getId(), host.getView());
            }
        }
        return BaselinePrompt.builder(BaselinePrompt.Kind.SELECT_ABILITY, getPlayer().getView().getId())
                .abilityCandidates(abilityCandidates)
                .cardCandidates(cardCandidates.values())
                .optional(true)
                .build();
    }
}
