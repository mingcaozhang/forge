package forge.baseline.engine;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.player.IGameEntitiesFactory;
import forge.game.player.Player;
import forge.game.player.PlayerController;

/**
 * A {@link LobbyPlayer} whose in-game player is driven by an
 * {@link AiPromptPlayerController}: the real, seeded AI, but one that also
 * surfaces its pass-priority decisions as {@code BaselinePrompt} snapshots (the
 * parity boundary). The engine binds itself to these lobby players when
 * {@link BaselineEngine#start()} runs.
 *
 * <p>Used by the Phase 36.4 AI-vs-AI parity run, where every seat is an AI seat
 * (no scripted player) but the harness still needs one comparable prompt
 * boundary per pass-priority decision.
 */
public class AiPromptLobbyPlayer extends LobbyPlayer implements IGameEntitiesFactory {

    private BaselineEngine engine;

    public AiPromptLobbyPlayer(String name) {
        super(name);
    }

    void bind(BaselineEngine engine) {
        this.engine = engine;
    }

    @Override
    public Player createIngamePlayer(Game game, int id) {
        Player player = new Player(getName(), game, id);
        player.setFirstController(new AiPromptPlayerController(game, player, this, engine));
        return player;
    }

    @Override
    public PlayerController createMindSlaveController(Player master, Player slave) {
        return new AiPromptPlayerController(master.getGame(), slave, this, engine);
    }

    @Override
    public void hear(LobbyPlayer player, String message) {
        // AI seats do not chat
    }
}
