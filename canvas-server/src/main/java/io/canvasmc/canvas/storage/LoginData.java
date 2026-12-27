package io.canvasmc.canvas.storage;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.players.NameAndId;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.stats.Stat;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.jspecify.annotations.Nullable;

/**
 * The files of a joining player, read and parsed before the player is created. Everything is handed out only once, and only
 * if the file was not touched in the meantime (for example by a plugin); otherwise the caller has to read it as usual.
 */
public final class LoginData {
    private final NameAndId player;
    private final Object dataStamp;
    private final Path advancementsFile;
    private final Object advancementsStamp;
    private final Path statsFile;
    private final Object statsStamp;
    private @Nullable Optional<CompoundTag> data;
    private PlayerAdvancements.@Nullable Data advancements;
    private @Nullable Map<Stat<?>, Integer> stats;

    private LoginData(final MinecraftServer server, final NameAndId player, final boolean withData) {
        final OrderedFileWriter writer = OrderedFileWriter.PLAYER_DATA;
        final String fileName = player.id() + ".json";
        this.player = player;
        // the stamps have to be older than the content
        this.dataStamp = withData ? server.getPlayerList().playerIo.canvas$stamp(player) : player;
        this.data = withData ? server.getPlayerList().loadPlayerData(player) : null;
        this.advancementsFile = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR).resolve(fileName);
        this.advancementsStamp = writer.stamp(this.advancementsFile);
        this.advancements = PlayerAdvancements.canvas$preload(server.getFixerUpper(), this.advancementsFile);
        this.statsFile = server.getWorldPath(LevelResource.PLAYER_STATS_DIR).resolve(fileName);
        this.statsStamp = writer.stamp(this.statsFile);
        this.stats = ServerStatsCounter.canvas$preload(server.getFixerUpper(), this.statsFile);
    }

    /**
     * Reads from the disk, not to be called on a tick thread.
     */
    public static LoginData load(final MinecraftServer server, final NameAndId player) {
        return new LoginData(server, player, true);
    }

    /**
     * Only the advancements and statistics. The player of the legacy login event is created before its data is loaded.
     * Reads from the disk, not to be called on a tick thread.
     */
    public static LoginData loadWithoutData(final MinecraftServer server, final NameAndId player) {
        return new LoginData(server, player, false);
    }

    /**
     * The result is still owned by this object.
     */
    public Optional<CompoundTag> peekData() {
        return this.data == null ? Optional.empty() : this.data;
    }

    /**
     * @return null if the data has to be loaded again
     */
    public @Nullable Optional<CompoundTag> takeData(final PlayerDataStorage storage) {
        final Optional<CompoundTag> data = this.data;
        this.data = null;
        return storage.getClass() == PlayerDataStorage.class && this.dataStamp.equals(storage.canvas$stamp(this.player)) ? data : null;
    }

    public PlayerAdvancements.@Nullable Data takeAdvancements(final Path file) {
        final PlayerAdvancements.Data advancements = this.advancements;
        this.advancements = null;
        return isUnchanged(file, this.advancementsFile, this.advancementsStamp) ? advancements : null;
    }

    public @Nullable Map<Stat<?>, Integer> takeStats(final Path file) {
        final Map<Stat<?>, Integer> stats = this.stats;
        this.stats = null;
        return isUnchanged(file, this.statsFile, this.statsStamp) ? stats : null;
    }

    private static boolean isUnchanged(final Path wanted, final Path loaded, final Object stamp) {
        return wanted.equals(loaded) && stamp.equals(OrderedFileWriter.PLAYER_DATA.stamp(loaded));
    }
}
