package forge.baseline.parity;

import forge.gamemodes.match.HostedMatch;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.gui.download.GuiDownloadService;
import forge.item.PaperCard;
import forge.localinstance.skin.FSkinProp;
import forge.localinstance.skin.ISkinImage;
import forge.sound.IAudioClip;
import forge.sound.IAudioMusic;
import forge.util.FSerializableFunction;
import forge.util.ImageFetcher;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

import org.jupnp.UpnpServiceConfiguration;

/**
 * Minimal {@link IGuiBase} for headless parity tooling. Only {@link #getAssetsDir()} is functional;
 * everything else throws, because the parity generators never touch the GUI.
 *
 * <p>{@code ForgeConstants} calls {@code GuiBase.getInterface().getAssetsDir()} during class init, so an
 * interface must be registered before any {@code ForgeConstants} field is read.
 */
final class HeadlessGuiBase implements IGuiBase {

    private static final String ASSETS_DIR = System.getProperty("forge.assets.dir", "../forge-gui/");

    private static final UnsupportedOperationException NOT =
            new UnsupportedOperationException("HeadlessGuiBase supports only getAssetsDir()");

    HeadlessGuiBase() {
        GuiBase.setInterface(this);
    }

    @Override
    public String getAssetsDir() {
        return ASSETS_DIR;
    }

    @Override public boolean isRunningOnDesktop() { return true; }
    @Override public boolean isGuiThread() { return true; }
    @Override public void invokeInEdtNow(Runnable runnable) { runnable.run(); }
    @Override public void invokeInEdtLater(Runnable runnable) { runnable.run(); }
    @Override public void invokeInEdtAndWait(Runnable proc) { proc.run(); }
    @Override public String getCurrentVersion() { return "0.0.0-headless"; }
    @Override public float getScreenScale() { return 1.0f; }
    @Override public int getSleevesCount() { return 1; }
    @Override public boolean isLibgdxPort() { throw NOT; }
    @Override public String getUserAgent() { throw NOT; }
    @Override public void runBackgroundTask(String message, Runnable task) { throw NOT; }
    @Override public ImageFetcher getImageFetcher() { throw NOT; }
    @Override public ISkinImage getSkinIcon(FSkinProp skinProp) { throw NOT; }
    @Override public ISkinImage getUnskinnedIcon(String path) { throw NOT; }
    @Override public ISkinImage getCardArt(PaperCard card, boolean backFace) { throw NOT; }
    @Override public ISkinImage createLayeredImage(PaperCard card, FSkinProp background, String overlayFilename, float opacity) { throw NOT; }
    @Override public void clearImageCache() { throw NOT; }
    @Override public String encodeSymbols(String str, boolean formatReminderText) { throw NOT; }
    @Override public void preventSystemSleep(boolean preventSleep) { throw NOT; }
    @Override public void download(GuiDownloadService service, Consumer<Boolean> callback) { throw NOT; }
    @Override public void copyToClipboard(String text) { throw NOT; }
    @Override public void browseToUrl(String url) throws IOException, URISyntaxException { throw NOT; }
    @Override public void showCardList(String title, String message, List<PaperCard> list) { throw NOT; }
    @Override public boolean showBoxedProduct(String title, String message, List<PaperCard> list) { throw NOT; }
    @Override public void showBugReportDialog(String title, String text, boolean showExitAppBtn) { throw NOT; }
    @Override public void showImageDialog(ISkinImage image, String message, String title) { throw NOT; }
    @Override public int showOptionDialog(String message, String title, FSkinProp icon, List<String> options, int defaultOption) { throw NOT; }
    @Override public String showInputDialog(String message, String title, FSkinProp icon, String initialInput, List<String> inputOptions, boolean isNumeric) { throw NOT; }
    @Override public String showFileDialog(String title, String defaultDir) { throw NOT; }
    @Override public File getSaveFile(File defaultFile) { throw NOT; }
    @Override public <T> List<T> order(String title, String top, int remainingObjectsMin, int remainingObjectsMax, List<T> sourceChoices, List<T> destChoices) { throw NOT; }
    @Override public <T> List<T> getChoices(String message, int min, int max, Collection<T> choices, Collection<T> selected, FSerializableFunction<T, String> display) { throw NOT; }
    @Override public PaperCard chooseCard(String title, String message, List<PaperCard> list) { throw NOT; }
    @Override public boolean isSupportedAudioFormat(File file) { throw NOT; }
    @Override public IAudioClip createAudioClip(String filename) { throw NOT; }
    @Override public IAudioMusic createAudioMusic(String filename) { throw NOT; }
    @Override public void startAltSoundSystem(String filename, boolean isSynchronized) { throw NOT; }
    @Override public IGuiGame getNewGuiGame() { throw NOT; }
    @Override public HostedMatch hostMatch() { throw NOT; }
    @Override public UpnpServiceConfiguration getUpnpPlatformService() { throw NOT; }
    @Override public boolean hasNetGame() { throw NOT; }
}
