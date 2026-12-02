package forge.gamemodes.net.rust;

import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.interfaces.IGameController;
import forge.trackable.TrackableCollection;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

public class RustGameLauncherShould {

    private IGuiBase previousGuiBase;

    @BeforeMethod
    public void mockGuiBase() {
        previousGuiBase = GuiBase.getInterface();
        final IGuiBase guiBase = Mockito.mock(IGuiBase.class);
        Mockito.doAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        }).when(guiBase).invokeInEdtLater(any());
        GuiBase.setInterface(guiBase);
    }

    @AfterMethod
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    @Test
    public void connectsOpensViewRegistersControllerAndFinishesOnOutcome() throws IOException {
        final String input = """
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false}}}
                {"line":"outcome","version":2,"outcome":"human"}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        final AtomicBoolean matchOver = new AtomicBoolean(false);

        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameLauncher launcher = new RustGameLauncher(gui, client, () -> matchOver.set(true));
            launcher.run(42L, "human-deck", "ai-deck", "Alice", "Bob");
        }

        Mockito.verify(gui).setOriginalGameController(any(), Mockito.any(IGameController.class));
        Mockito.verify(gui).openView(any(TrackableCollection.class));
        Mockito.verify(gui).afterGameEnd();
        assertThat(matchOver.get()).isTrue();
    }

    @Test
    public void reportsErrorAndFinishesWithoutOpeningView() throws IOException {
        final String input = """
                {"line":"hello","version":2}
                {"line":"error","version":2,"message":"boom"}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        final AtomicBoolean matchOver = new AtomicBoolean(false);

        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameLauncher launcher = new RustGameLauncher(gui, client, () -> matchOver.set(true));
            launcher.run(1L, "deck-1", "deck-2", "Alice", "Bob");
        }

        Mockito.verify(gui).showErrorDialog(Mockito.contains("boom"), Mockito.anyString());
        Mockito.verify(gui, Mockito.never()).openView(any(TrackableCollection.class));
        Mockito.verify(gui).afterGameEnd();
        assertThat(matchOver.get()).isTrue();
    }
}
