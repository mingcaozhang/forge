package forge.baseline.parity;

import forge.baseline.action.BaselineAction;
import forge.baseline.state.BaselineSnapshot;
import forge.baseline.trajectory.ActionPolicy;
import forge.card.mana.ManaCost;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbilityView;
import forge.game.zone.ZoneType;

import java.util.List;

/**
 * The named built-in deterministic policies the parity runner accepts via
 * {@code --policy}. A policy maps the pending prompt snapshot (state plus the
 * engine-computed legal candidates) to the {@link BaselineAction} fed to answer
 * it, and must be a pure function of the snapshot — the Rust parity runner
 * implements the same names with the same decisions, so both sides produce the
 * same report for the same input.
 *
 * <p>Known policies:
 * <ul>
 *   <li>{@code fixed} — the Phase 30 golden-trace policy: play a land from hand
 *       when one is a legal candidate, otherwise cast the commander from the
 *       command zone once three lands are untapped, otherwise pass priority;
 *       concede once the game reaches player turn {@link #FIXED_CONCEDE_TURN}.
 *       This is the policy that produced the committed golden traces.</li>
 *   <li>{@code pass} — always pass priority ({@code Ok}); the match ends by a
 *       natural condition (typically an empty library).</li>
 *   <li>{@code sweep} — the Phase 40.2.2 single-card sweep policy: on the
 *       scripted player's turn, cast the first non-land spell in hand (the card
 *       under test) once it is payable from untapped basic-land mana (mirroring
 *       the Rust {@code can_cast} check), otherwise drop the first land in hand,
 *       otherwise pass; concede once the game reaches player turn
 *       {@link #SWEEP_CONCEDE_TURN}. Targeting of a cast spell is left to the
 *       inherited AI, so the policy only ever plays cards or passes.</li>
 * </ul>
 */
public final class ParityPolicies {

    /** The player turn at which {@code fixed} concedes (bounds the game). */
    public static final int FIXED_CONCEDE_TURN = 7;

    /** The player turn at which {@code sweep} concedes (bounds the sweep). */
    public static final int SWEEP_CONCEDE_TURN = 5;

    private ParityPolicies() {
    }

    /** Looks up a policy by name; unknown names fail fast with the known set. */
    public static ActionPolicy byName(String name) {
        switch (name) {
            case "fixed":
                return ParityPolicies::fixed;
            case "pass":
                return snapshot -> new BaselineAction.Ok();
            case "sweep":
                return ParityPolicies::sweep;
            default:
                throw new ParityException(
                        "unknown policy '" + name + "' (known: fixed, pass, sweep)");
        }
    }

    /** The {@code fixed} policy; see the class javadoc. */
    public static BaselineAction fixed(BaselineSnapshot snapshot) {
        GameView game = snapshot.getGameView();
        if (game.getTurn() >= FIXED_CONCEDE_TURN) {
            return new BaselineAction.Concede();
        }
        PlayerView me = game.getPlayers().get(0);
        for (SpellAbilityView ability : snapshot.getPrompt().getAbilityCandidates()) {
            CardView host = ability.getHostCard();
            if (host != null && host.getCurrentState().isLand() && me.getHand().contains(host)) {
                return new BaselineAction.SelectCard(host, null);
            }
        }
        List<CardView> commanders = me.getCommanders();
        if (!commanders.isEmpty() && commanders.get(0).getZone() == ZoneType.Command) {
            int untapped = 0;
            for (CardView card : me.getBattlefield()) {
                if (card.getCurrentState().isLand() && !card.isTapped()) {
                    untapped++;
                }
            }
            if (untapped >= 3) {
                return new BaselineAction.SelectCard(commanders.get(0), null);
            }
        }
        return new BaselineAction.Ok();
    }

    /** The {@code sweep} policy; see the class javadoc. */
    public static BaselineAction sweep(BaselineSnapshot snapshot) {
        GameView game = snapshot.getGameView();
        if (game.getTurn() >= SWEEP_CONCEDE_TURN) {
            return new BaselineAction.Concede();
        }
        PlayerView me = game.getPlayers().get(0);
        // First pass: the card under test — the first non-land spell in hand
        // that is a legal candidate AND payable from untapped mana. Forge's own
        // cost check (CostPartMana.canPay) is a no-op, so an unpayable spell
        // still appears as a legal candidate; selecting it would make the game
        // pass priority and re-prompt the same unpayable target forever. We
        // mirror the Rust parity policy's `can_cast`/`plan_pay` check so both
        // sides cast the target at the same step.
        for (SpellAbilityView ability : snapshot.getPrompt().getAbilityCandidates()) {
            CardView host = ability.getHostCard();
            if (host != null && !host.getCurrentState().isLand() && me.getHand().contains(host)) {
                if (payableFromUntapped(me, host.getCurrentState().getManaCost())) {
                    return new BaselineAction.SelectCard(host, null);
                }
            }
        }
        // Second pass: drop the first land in hand (canonical zone/id order).
        for (SpellAbilityView ability : snapshot.getPrompt().getAbilityCandidates()) {
            CardView host = ability.getHostCard();
            if (host != null && host.getCurrentState().isLand() && me.getHand().contains(host)) {
                return new BaselineAction.SelectCard(host, null);
            }
        }
        return new BaselineAction.Ok();
    }

    /**
     * Whether {@code me} can pay {@code cost} from its untapped basic-land mana,
     * mirroring the Rust {@code can_cast}/{@code plan_pay} check. The pool is
     * the untapped basic lands on the battlefield (the mana pool is empty at
     * every main-phase prompt, because mana is tapped and spent within a single
     * cast); each basic land contributes its single color under the parity
     * model's mapping (Plains→W, Island→U, Swamp→B, Mountain→R, Forest→G).
     * Every rigid color slot must be covered by a land of that color, then the
     * generic any-mana portion by whatever remains. Hybrid, phyrexian, and
     * {@code X} slots are out of scope for the Phase 40.2.2 sweep cards.
     */
    private static boolean payableFromUntapped(PlayerView me, ManaCost cost) {
        if (cost == null || cost.isNoCost()) {
            return true;
        }
        int[] pool = new int[5]; // W U B R G
        for (CardView card : me.getBattlefield()) {
            if (card.isTapped() || !card.getCurrentState().isLand()) {
                continue;
            }
            int color = basicLandColor(card.getCurrentState().getName());
            if (color >= 0) {
                pool[color]++;
            }
        }
        int[] shards = cost.getColorShardCounts(); // 0..4 = W U B R G, 5 = colorless
        int generic = cost.getGenericCost() + shards[5];
        int remaining = 0;
        for (int c = 0; c < 5; c++) {
            int need = shards[c];
            if (pool[c] < need) {
                return false;
            }
            remaining += pool[c] - need;
        }
        return remaining >= generic;
    }

    /** The parity-model basic-land color index (0=W 1=U 2=B 3=R 4=G), or -1. */
    private static int basicLandColor(String name) {
        if (name == null) {
            return -1;
        }
        switch (name) {
            case "Plains":
                return 0;
            case "Island":
                return 1;
            case "Swamp":
                return 2;
            case "Mountain":
                return 3;
            case "Forest":
                return 4;
            default:
                return -1;
        }
    }
}
