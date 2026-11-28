package dev.obsidian.client.module;

import dev.obsidian.client.WorldEvents;
import dev.obsidian.client.render.Draw;
import dev.obsidian.client.render.Notifications;
import dev.obsidian.client.render.Theme;
import dev.obsidian.client.setting.ActionSetting;
import dev.obsidian.client.setting.BoolSetting;
import dev.obsidian.client.setting.IntSetting;
import dev.obsidian.client.setting.ModeSetting;
import dev.obsidian.client.setting.Section;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3x2fStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Zeigt in einer Liste, was andere Spieler gerade machen (baut ab, fliegt, schleicht …),
 * und meldet frisch gegrabene Schaechte nach unten sowie Abbau-Drops in dem Moment.
 */
public class ActivityInspector extends Module {
    // ---------------- Anzeigen ----------------
    private final ModeSetting target = new ModeSetting("Ziel", 0, "Alle Spieler", "Nächster");
    private final BoolSetting heldItem = new BoolSetting("Gehaltenes Item", true);
    private final BoolSetting armor = new BoolSetting("Rüstung", true);
    private final BoolSetting healthShow = new BoolSetting("Leben", true);
    private final BoolSetting statusShow = new BoolSetting("Was er gerade macht", true);
    private final BoolSetting arrowShow = new BoolSetting("Richtungspfeil", true);
    private final BoolSetting coords = new BoolSetting("Koordinaten", false);
    private final BoolSetting look = new BoolSetting("Blickrichtung", false);
    private final BoolSetting lastActive = new BoolSetting("Zuletzt aktiv", true);
    private final BoolSetting outOfSight = new BoolSetting("Außer Sicht (zuletzt gesehen)", true);

    private final IntSetting opacity = new IntSetting("Deckkraft", 80, 20, 100, 10, "%", "%");
    private final ModeSetting hudPos = new ModeSetting("HUD-Position", 0, "Oben links", "Oben rechts", "Links Mitte");
    private final IntSetting size = new IntSetting("Größe", 100, 70, 150, 10, "%", "%");
    private final IntSetting maxShown = new IntSetting("Max. Spieler", 6, 1, 12, 1, "Spieler", "Spieler");

    // ---------------- Abbau-Alarm (Drops) ----------------
    private final BoolSetting itemAlarm = new BoolSetting("Abbau-Drops melden", true);
    private final BoolSetting itemUnderground = new BoolSetting("Nur unterirdisch (kein Himmel)", true);
    private final IntSetting itemGrowMin = new IntSetting("Ab Items an einer Stelle", 1, 1, 64, 1, "Item", "Items");
    private final BoolSetting itemChat = new BoolSetting("Item-Alarm auch im Chat", false);

    /** Gerade abgebaute Bloecke (gepackte BlockPos) -> Zeitpunkt in ms, nur die letzten Sekunden. */
    private final Map<Long, Long> recentBreaks = new HashMap<>();
    /** Item-Entities, die wir schon kennen (alles, was einfach nur neu ins Sichtfeld laedt, landet hier ohne Alarm). */
    private Set<Integer> knownItems = new HashSet<>();

    /** Neue Items, zu denen der passende Block-Abbau evtl. erst gleich vom Server kommt. */
    private static final class Waiting {
        final int id;
        final Vec3 pos;
        final long firstSeen;

        Waiting(int id, Vec3 pos, long firstSeen) {
            this.id = id;
            this.pos = pos;
            this.firstSeen = firstSeen;
        }
    }

    private final List<Waiting> waiting = new ArrayList<>();

    /** Eine Stelle, an der gerade abgebaut wird – gibt genau eine Meldung. */
    private static final class Dig {
        Vec3 pos;
        int items;
        long lastDrop;
        boolean reported;
        final Map<String, Integer> byName = new HashMap<>();

        Dig(Vec3 pos, long now) {
            this.pos = pos;
            this.lastDrop = now;
        }
    }

    private final List<Dig> digs = new ArrayList<>();
    /** So lange darf ein Item nach dem Abbau (oder davor) auftauchen. */
    private static final long DROP_MATCH_MS = 1_500L;
    /** Ohne neue Drops so lange -> die Stelle ist "fertig", spaeter gibt es wieder eine Meldung. */
    private static final long DIG_QUIET_MS = 15_000L;

    // ---------------- Schacht-Alarm ----------------
    private final BoolSetting shaftAlarm = new BoolSetting("Gänge nach unten melden", true);
    private final IntSetting shaftDepth = new IntSetting("Mindesttiefe", 5, 3, 30, 1, "Block", "Blöcke");
    private final IntSetting shaftWindow = new IntSetting("Nur abgebaut in den letzten", 15, 1, 60, 1, "Minute", "Minuten");
    private final BoolSetting shaftRepeat = new BoolSetting("Tiefer gegraben → erneut melden", true);
    private final BoolSetting shaftCoords = new BoolSetting("Koordinaten in der Meldung", true);
    private final BoolSetting shaftChat = new BoolSetting("Zusätzlich im Chat", false);
    private final BoolSetting shaftDebug = new BoolSetting("Diagnose im Chat (alle 10 s)", false);
    private final ActionSetting shaftTest = new ActionSetting("Meldung testen", "Test", () ->
            Notifications.push("2×2-GANG NACH UNTEN · Test", "7 Blöcke tief · bis Y 52 · X 0 Z 0", Theme.ACCENT_2));

    private final int[] received = new int[3];
    private int newlyMined = 0;

    /** Uhr in ms (austauschbar fuer Tests). */
    static java.util.function.LongSupplier clock = System::currentTimeMillis;
    /** Alle 10 Bloecke mehr Tiefe gibt es eine neue Meldung. */
    private static final int REPEAT_STEP = 10;
    private static final int MINED_MAX = 30000;

    private record Track(Vec3 pos, float yaw, long lastChange) {}

    private final Map<UUID, Track> tracks = new HashMap<>();
    private long now = 0;

    /** Vom Server bestaetigt abgebaute Bloecke (gepackte BlockPos) -> Zeitpunkt in ms. */
    private final Map<Long, Long> mined = new HashMap<>();
    /** Neu abgebaute Bloecke, die am Tick-Ende geprueft werden (Sammel-Updates sind dann komplett). */
    private final Set<Long> pending = new LinkedHashSet<>();

    /** Bereits gemeldete Schaechte (Grundflaeche + gemeldete Tiefe). */
    private static final class Shaft {
        int minX, maxX, minZ, maxZ, depth;
        long lastSeen;

        Shaft(int minX, int maxX, int minZ, int maxZ, int depth, long lastSeen) {
            this.lastSeen = lastSeen;
            this.minX = minX;
            this.maxX = maxX;
            this.minZ = minZ;
            this.maxZ = maxZ;
            this.depth = depth;
        }

        boolean touches(int x0, int x1, int z0, int z1) {
            return x0 <= maxX + 1 && x1 >= minX - 1 && z0 <= maxZ + 1 && z1 >= minZ - 1;
        }
    }

    private final List<Shaft> reported = new ArrayList<>();
    /** Groesste Breite, die bei der Flaechensuche noch verfolgt wird. */
    private static final int MAX_SPAN = 32;
    private int shown = 0, ghostsShown = 0;

    public ActivityInspector() {
        super("Activity Inspector", "Zeigt dir, was andere Spieler gerade machen.", Icon.EYE, true);
        sections.add(new Section("Anzeigen", heldItem, armor, healthShow, statusShow, arrowShow, coords, look,
                lastActive, outOfSight)
                .withNote("„Was er gerade macht“: baut ab (mit Block), fliegt mit Elytra, schwimmt, schleicht, "
                        + "sprintet, isst/benutzt etwas, reitet, schläft – oder ist AFK."));
        sections.add(new Section("Item-Alarm", itemAlarm, itemUnderground, itemGrowMin, itemChat)
                .withNote("Meldet nur, wenn ein anderer Spieler in dem Moment einen Block abbaut und dabei ein Item "
                        + "herausfällt (z. B. Stein → Bruchstein). Items, die nur neu geladen werden, weil du näher "
                        + "kommst, oder die jemand wegwirft, zählen nicht. Pro Abbau-Stelle gibt es eine Meldung; "
                        + "nach 15 s Ruhe dort wieder eine neue. Unterirdisch heißt: kein freier Blick zum Himmel."));
        sections.add(new Section("Ziel", target));
        sections.add(new Section("Darstellung", opacity, hudPos, size, maxShown));
        sections.add(new Section("Schacht-Alarm", shaftAlarm, shaftDepth, shaftWindow, shaftRepeat, shaftCoords, shaftChat,
                        shaftDebug, shaftTest)
                .withNote("Meldet frisch abgebaute, gerade Gänge nach unten – egal wie breit "
                        + "(1×1, 2×1, 3×3, 5×5 …). Alte Gänge zählen nicht: Jeder Block muss "
                        + "im eingestellten Zeitraum abgebaut worden sein, während du in Reichweite warst. "
                        + "Deine eigenen zählen nicht, zerfallendes Laub und Pflanzen auch nicht.")
                .asWide());
    }

    @Override
    public String status() {
        if (shown == 0 && ghostsShown == 0) return "niemand in Sicht";
        String s = shown == 1 ? "1 Spieler" : shown + " Spieler";
        if (ghostsShown > 0) s += " · " + ghostsShown + " weg";
        return s;
    }

    // ---------------- Schacht-Alarm ----------------

    /**
     * Aus WorldEvents: der Server hat einen Block geaendert. Mehrere Stellen melden dieselbe
     * Aenderung evtl. doppelt - das ist egal, weil wir nur Positionen speichern.
     */
    public void onServerBlockChange(BlockPos pos, BlockState oldState, BlockState newState, int source) {
        if (!isEnabled()) return;
        if (itemAlarm.get() && newState.isAir() && !oldState.isAir() && oldState.getFluidState().isEmpty()) {
            recentBreaks.put(pos.asLong(), clock.getAsLong());
        }
        if (!shaftAlarm.get()) return;
        if (source >= 0 && source < received.length) received[source]++;
        long key = pos.asLong();
        if (!newState.isAir()) {
            mined.remove(key);
            return;
        }
        // Nur echte Bloecke, die zu Luft werden (keine Fluessigkeiten, keine eigene Vorhersage)
        if (oldState.isAir() || !oldState.getFluidState().isEmpty()) return;
        // Natuerliches zaehlt nicht: zerfallendes Laub, Gras/Blumen/Schnee
        if (oldState.is(BlockTags.LEAVES) || oldState.canBeReplaced()) return;
        if (mined.put(key, clock.getAsLong()) == null) newlyMined++;
        pending.add(key);
    }

    /** Neue Welt/Server: alles vergessen. */
    public void resetShafts() {
        recentBreaks.clear();
        knownItems.clear();
        waiting.clear();
        digs.clear();
        mined.clear();
        pending.clear();
        reported.clear();
        tracks.clear();
    }

    /** Wie lange ein abgebauter Block als "frisch" gilt (Einstellung, Standard 15 min). */
    private long windowMs() {
        return shaftWindow.get() * 60_000L;
    }

    /** Frisch abgebaut (innerhalb des Zeitfensters) und immer noch Luft? */
    private boolean isMined(ClientLevel level, int x, int y, int z) {
        Long t = mined.get(BlockPos.asLong(x, y, z));
        if (t == null || clock.getAsLong() - t > windowMs()) return false;
        return level.getBlockState(new BlockPos(x, y, z)).isAir();
    }

    private void processShafts(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null) return;
        if (now % 200 == 0 || mined.size() > MINED_MAX) {
            long limit = clock.getAsLong() - windowMs();
            mined.values().removeIf(t -> t < limit);
            // Schaechte, an denen im Zeitraum nicht mehr gegraben wurde, vergessen:
            // wird dort spaeter weitergegraben, ist das wieder ein neuer Gang.
            reported.removeIf(sh -> sh.lastSeen < limit);
            while (mined.size() > MINED_MAX) {
                Iterator<Long> it = mined.keySet().iterator();
                it.next();
                it.remove();
            }
        }
        if (pending.isEmpty()) return;
        List<Long> todo = new ArrayList<>(pending);
        pending.clear();
        Set<Long> columns = new HashSet<>();
        int minDepth = shaftDepth.get();
        for (long key : todo) {
            int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
            if (!columns.add(BlockPos.asLong(x, y, z))) continue;
            if (!isMined(level, x, y, z)) continue;

            // 1. Senkrechte Saeule aus abgebauten Bloecken durch diesen Block
            int top = y, bottom = y;
            while (top - y < 384 && isMined(level, x, top + 1, z)) top++;
            while (y - bottom < 384 && isMined(level, x, bottom - 1, z)) bottom--;
            int depth = top - bottom + 1;
            if (depth < minDepth) continue;

            // Schon gemeldet und (noch) nicht 10 tiefer? Dann sparen wir uns die Flaechensuche.
            Shaft known = find(x, x, z, z);
            if (known != null) known.lastSeen = clock.getAsLong();
            if (known != null && (!shaftRepeat.get() || depth < known.depth + REPEAT_STEP)) continue;

            // 2. Grundflaeche: auf jeder Ebene der Saeule alle verbundenen abgebauten Bloecke
            // Zellen, die nur auf wenigen Ebenen offen sind (z. B. ein Seitentunnel), zaehlen nicht zur Breite.
            Map<Long, Integer> hits = new HashMap<>();
            for (int ly = bottom; ly <= top; ly++) floodLayer(level, x, ly, z, hits);
            int need = Math.max(2, depth / 2);
            int[] box = { x, x, z, z };
            for (Map.Entry<Long, Integer> e : hits.entrySet()) {
                if (e.getValue() < need) continue;
                int cx = BlockPos.getX(e.getKey()), cz = BlockPos.getZ(e.getKey());
                box[0] = Math.min(box[0], cx);
                box[1] = Math.max(box[1], cx);
                box[2] = Math.min(box[2], cz);
                box[3] = Math.max(box[3], cz);
            }
            int layerTop = top, layerBottom = bottom;
            // Tiefe des ganzen Schachts = laengste Saeule in der Grundflaeche
            for (int cx = box[0]; cx <= box[1]; cx++) {
                for (int cz = box[2]; cz <= box[3]; cz++) {
                    if (!isMined(level, cx, y, cz)) continue;
                    int t = y, b = y;
                    while (t - y < 384 && isMined(level, cx, t + 1, cz)) t++;
                    while (y - b < 384 && isMined(level, cx, b - 1, cz)) b--;
                    if (t - b > layerTop - layerBottom) {
                        layerTop = t;
                        layerBottom = b;
                    }
                }
            }
            report(mc, box, layerTop, layerBottom);
        }
    }

    /** Sucht auf Hoehe y alle mit (x, z) verbundenen abgebauten Bloecke und zaehlt sie je Spalte. */
    private void floodLayer(ClientLevel level, int x, int y, int z, Map<Long, Integer> hits) {
        ArrayDeque<long[]> queue = new ArrayDeque<>();
        Set<Long> seen = new HashSet<>();
        queue.add(new long[] { x, z });
        seen.add(BlockPos.asLong(x, y, z));
        int cells = 0;
        int[][] dirs = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
        while (!queue.isEmpty() && cells < MAX_SPAN * MAX_SPAN) {
            long[] c = queue.poll();
            int cx = (int) c[0], cz = (int) c[1];
            cells++;
            hits.merge(BlockPos.asLong(cx, 0, cz), 1, Integer::sum);
            for (int[] d : dirs) {
                int nx = cx + d[0], nz = cz + d[1];
                if (Math.abs(nx - x) >= MAX_SPAN || Math.abs(nz - z) >= MAX_SPAN) continue;
                if (!seen.add(BlockPos.asLong(nx, y, nz))) continue;
                if (isMined(level, nx, y, nz)) queue.add(new long[] { nx, nz });
            }
        }
    }

    private Shaft find(int x0, int x1, int z0, int z1) {
        for (Shaft sh : reported) {
            if (sh.touches(x0, x1, z0, z1)) return sh;
        }
        return null;
    }

    private void report(Minecraft mc, int[] box, int top, int bottom) {
        int depth = top - bottom + 1;
        Shaft known = find(box[0], box[1], box[2], box[3]);
        boolean deeper = known != null;
        if (known != null) {
            if (!shaftRepeat.get() || depth < known.depth + REPEAT_STEP) return;
            known.minX = Math.min(known.minX, box[0]);
            known.maxX = Math.max(known.maxX, box[1]);
            known.minZ = Math.min(known.minZ, box[2]);
            known.maxZ = Math.max(known.maxZ, box[3]);
            known.depth = depth;
            known.lastSeen = clock.getAsLong();
        } else {
            reported.add(new Shaft(box[0], box[1], box[2], box[3], depth, clock.getAsLong()));
            if (reported.size() > 200) reported.remove(0);
        }

        int w = box[1] - box[0] + 1, d = box[3] - box[2] + 1;
        String sizeText = Math.max(w, d) + "×" + Math.min(w, d);
        int cx = (box[0] + box[1]) / 2, cz = (box[2] + box[3]) / 2;
        String who = nearestPlayerName(mc, cx + 0.5, (top + bottom) / 2.0, cz + 0.5);
        String title = (deeper ? "TIEFER: " : "") + sizeText + "-GANG NACH UNTEN" + (who != null ? " · " + who : "");
        String dir = mc.player != null ? " · " + ChunkFinder.compass(cx + 0.5 - mc.player.getX(), cz + 0.5 - mc.player.getZ()) : "";
        String line = depth + " Blöcke tief · bis Y " + bottom
                + (shaftCoords.get() ? " · X " + cx + " Z " + cz : "") + dir;
        int color = w * d == 1 ? Theme.ACCENT : Theme.ACCENT_2;
        Notifications.push(title, line, color);
        if (shaftChat.get() && mc.player != null) {
            mc.player.displayClientMessage(Component.literal("§6[Obsidian] §f" + title + " §7– " + line), false);
        }
    }

    // ---------------- Item-Alarm ----------------

    /**
     * Laeuft jeden Tick. Ein Item zaehlt nur, wenn es NEU auftaucht und direkt daneben gerade
     * (innerhalb von 1,5 s) ein Block abgebaut wurde. Alles andere – Items, die beim Naeherkommen
     * nachgeladen werden, weggeworfene Items, alte Haufen – loest keine Meldung aus.
     */
    private void trackDrops(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) return;
        long nowMs = clock.getAsLong();
        recentBreaks.values().removeIf(t -> nowMs - t > 5_000L);
        waiting.removeIf(w -> nowMs - w.firstSeen > DROP_MATCH_MS);

        Set<Integer> present = new HashSet<>();
        Map<Integer, ItemEntity> byId = new HashMap<>();
        for (Entity e : level.entitiesForRendering()) {
            if (!(e instanceof ItemEntity it)) continue;
            present.add(it.getId());
            byId.put(it.getId(), it);
            if (!knownItems.contains(it.getId())) waiting.add(new Waiting(it.getId(), it.position(), nowMs));
        }
        knownItems = present;

        for (Iterator<Waiting> iter = waiting.iterator(); iter.hasNext(); ) {
            Waiting w = iter.next();
            ItemEntity it = byId.get(w.id);
            if (it == null) { // schon aufgesammelt / zusammengefuegt
                iter.remove();
                continue;
            }
            if (it.getItem().isEmpty()) continue; // Item-Daten kommen evtl. einen Tick spaeter
            BlockPos broken = brokenBlockNear(w.pos, w.firstSeen);
            if (broken == null) continue; // vielleicht kommt der Abbau gleich noch
            iter.remove();
            if (itemUnderground.get() && level.canSeeSky(BlockPos.containing(w.pos))) continue;
            Vec3 at = Vec3.atCenterOf(broken);
            if (isOwnDig(mc, at)) continue;
            addDrop(mc, at, it.getItem().getHoverName().getString(), it.getItem().getCount(), nowMs);
        }

        // Fertige Abbau-Stellen vergessen
        digs.removeIf(d -> nowMs - d.lastDrop > DIG_QUIET_MS);
    }

    /** Ein Block, der zeitlich passend direkt bei dieser Item-Position abgebaut wurde, sonst null. */
    private BlockPos brokenBlockNear(Vec3 itemPos, long seen) {
        int bx = (int) Math.floor(itemPos.x), by = (int) Math.floor(itemPos.y), bz = (int) Math.floor(itemPos.z);
        BlockPos best = null;
        double bestD = 1.75 * 1.75;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 2; dy++) {
                    long key = BlockPos.asLong(bx + dx, by + dy, bz + dz);
                    Long t = recentBreaks.get(key);
                    if (t == null || Math.abs(seen - t) > DROP_MATCH_MS) continue;
                    BlockPos p = BlockPos.of(key);
                    double d = Vec3.atCenterOf(p).distanceToSqr(itemPos);
                    if (d < bestD) {
                        bestD = d;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    /** Hast du selbst abgebaut? (Du bist naeher dran als jeder andere sichtbare Spieler.) */
    private static boolean isOwnDig(Minecraft mc, Vec3 at) {
        double mine = mc.player.position().distanceToSqr(at);
        if (mine > 7 * 7) return false;
        for (AbstractClientPlayer p : mc.level.players()) {
            if (p != mc.player && p.position().distanceToSqr(at) < mine) return false;
        }
        return true;
    }

    private void addDrop(Minecraft mc, Vec3 at, String name, int count, long nowMs) {
        Dig dig = null;
        for (Dig d : digs) {
            if (d.pos.distanceToSqr(at) < 8 * 8) {
                dig = d;
                break;
            }
        }
        if (dig == null) {
            dig = new Dig(at, nowMs);
            digs.add(dig);
        }
        dig.pos = at; // wandert mit, wenn jemand einen Gang graebt
        dig.lastDrop = nowMs;
        dig.items += count;
        dig.byName.merge(name, count, Integer::sum);
        if (dig.reported || dig.items < itemGrowMin.get()) return;
        dig.reported = true;

        String top = dig.byName.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(name);
        String where = "X " + (int) Math.floor(at.x) + " Y " + (int) Math.floor(at.y) + " Z " + (int) Math.floor(at.z);
        String who = nearestPlayerName(mc, at.x, at.y, at.z);
        String dir = ChunkFinder.compass(at.x - mc.player.getX(), at.z - mc.player.getZ());
        itemAlert(mc, "JEMAND BAUT GERADE AB" + (who != null ? " · " + who : ""),
                top + " gedroppt · " + where + (dir.isEmpty() ? "" : " · " + dir), Theme.ACCENT);
    }

    private void itemAlert(Minecraft mc, String title, String line, int color) {
        Notifications.push(title, line, color);
        if (itemChat.get() && mc.player != null) {
            mc.player.displayClientMessage(Component.literal("§6[Obsidian] §f" + title + " §7– " + line), false);
        }
    }

    /** Name des naechsten anderen Spielers in der Naehe des Schachts (sonst null). */
    private static String nearestPlayerName(Minecraft mc, double x, double y, double z) {
        if (mc.level == null) return null;
        AbstractClientPlayer best = null;
        double bestD = 12 * 12;
        for (AbstractClientPlayer p : mc.level.players()) {
            if (p == mc.player) continue;
            double dx = p.getX() - x, dz = p.getZ() - z;
            double d = dx * dx + dz * dz;
            if (d < bestD) {
                bestD = d;
                best = p;
            }
        }
        return best == null ? null : best.getName().getString();
    }

    // ---------------- Tick ----------------

    @Override
    public void onTick(Minecraft mc) {
        now++;
        if (mc.level == null) return;
        processShafts(mc);
        if (itemAlarm.get()) trackDrops(mc);
        if (shaftDebug.get() && now % 200 == 0 && mc.player != null) {
            mc.player.displayClientMessage(Component.literal("§6[Obsidian] §7Schacht-Diagnose (10 s): §fBlock-Updates "
                    + received[WorldEvents.SRC_PACKET] + " · Sammel-Updates " + received[WorldEvents.SRC_SECTION]
                    + " · Level " + received[WorldEvents.SRC_LEVEL]
                    + " §7| §fneu abgebaut " + newlyMined + " · gemerkt " + mined.size()), false);
            java.util.Arrays.fill(received, 0);
            newlyMined = 0;
        }
        for (AbstractClientPlayer p : mc.level.players()) {
            if (p == mc.player) continue;
            Track old = tracks.get(p.getUUID());
            Vec3 pos = p.position();
            float yaw = p.getYRot();
            boolean moved = old == null || old.pos.distanceToSqr(pos) > 0.0004 || Math.abs(old.yaw - yaw) > 0.5f
                    || p.swinging || PlayerMemory.mining(p.getId()) != null;
            tracks.put(p.getUUID(), new Track(pos, yaw, moved ? now : old.lastChange));
        }
        if (now % 1200 == 0) {
            // Spieler, die laenger weg sind, nicht ewig mitschleppen
            Set<UUID> present = new HashSet<>();
            for (AbstractClientPlayer p : mc.level.players()) present.add(p.getUUID());
            tracks.keySet().removeIf(id -> !present.contains(id));
        }
    }

    // ---------------- HUD ----------------

    private record Chip(String text, int color) {}

    @Override
    public void renderOverlay(Minecraft mc, GuiGraphics g, DeltaTracker delta) {
        if (mc.level == null || mc.player == null) return;
        float pt = delta.getGameTimeDeltaPartialTick(true);
        List<AbstractClientPlayer> players = new ArrayList<>();
        for (AbstractClientPlayer p : mc.level.players()) {
            if (p != mc.player && !p.isSpectator()) players.add(p);
        }
        List<PlayerMemory.Ghost> ghosts = outOfSight.get() && target.index() == 0
                ? PlayerMemory.ghosts(5 * 60_000L) : new ArrayList<>();
        players.sort(Comparator.comparingDouble(p -> p.distanceToSqr(mc.player)));
        if (target.index() == 1 && !players.isEmpty()) players = players.subList(0, 1);
        ghosts.sort(Comparator.comparingLong(gh -> -gh.lastSeen));
        int limit = maxShown.get();
        if (players.size() > limit) players = players.subList(0, limit);
        int ghostLimit = Math.max(0, limit - players.size());
        if (ghosts.size() > ghostLimit) ghosts = ghosts.subList(0, ghostLimit);
        shown = players.size();
        ghostsShown = ghosts.size();
        if (players.isEmpty() && ghosts.isEmpty()) return;

        Font font = mc.font;
        float alpha = opacity.get() / 100f;
        float scale = size.get() / 100f;
        int w = 200;

        // Hoehe vorab berechnen
        int h = 20;
        for (AbstractClientPlayer p : players) h += cardHeight(p) + 4;
        for (int i = 0; i < ghosts.size(); i++) h += 22 + 4;
        h += 2;

        int sw = Math.round(g.guiWidth() / scale), sh = Math.round(g.guiHeight() / scale);
        int x, y;
        switch (hudPos.index()) {
            case 1 -> {
                x = sw - w - 8;
                y = 8 + Math.round(Notifications.occupiedHeight() / scale);
            }
            case 2 -> {
                x = 8;
                y = Math.max(8, sh / 2 - h / 2);
            }
            default -> {
                x = 8;
                y = 8;
            }
        }

        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.scale(scale, scale);

        Draw.card(g, x, y, w, h, 7f, Theme.withAlpha(Theme.CARD_DARK, alpha), Theme.withAlpha(Theme.PANEL_BORDER, alpha));
        Draw.accentLine(g, x + 6, y, w - 12, Theme.ACCENT, Theme.ACCENT_2);
        g.drawString(font, "ACTIVITY INSPECTOR", x + 8, y + 7, Theme.ACCENT, false);
        String count = players.size() + (ghosts.isEmpty() ? "" : " + " + ghosts.size());
        g.drawString(font, count, x + w - 8 - font.width(count), y + 7, Theme.FAINT, false);

        int cy = y + 20;
        for (AbstractClientPlayer p : players) {
            int ch = cardHeight(p);
            drawCard(mc, g, font, p, x + 4, cy, w - 8, ch, alpha, pt);
            cy += ch + 4;
        }
        long nowMs = System.currentTimeMillis();
        for (PlayerMemory.Ghost gh : ghosts) {
            Draw.rrect(g, x + 4, cy, w - 8, 22, 5f, Theme.withAlpha(Theme.CARD, alpha * 0.6f));
            Draw.circle(g, x + 13, cy + 7, 7f, Theme.withAlpha(Theme.fromName(gh.name), 0.45f));
            g.drawString(font, font.plainSubstrByWidth(gh.name, w - 70), x + 21, cy + 3, Theme.withAlpha(Theme.TEXT, 0.7f), false);
            double dist = Math.sqrt(gh.pos.distanceToSqr(mc.player.position()));
            String d = "~" + Math.round(dist) + " m";
            g.drawString(font, d, x + w - 10 - font.width(d), cy + 3, Theme.FAINT, false);
            long secs = (nowMs - gh.lastSeen) / 1000;
            String l = "außer Sicht · vor " + (secs < 60 ? secs + " s" : (secs / 60) + " min")
                    + " · " + ChunkFinder.compass(gh.pos.x - mc.player.getX(), gh.pos.z - mc.player.getZ());
            g.drawString(font, l, x + 21, cy + 12, Theme.FAINT, false);
            cy += 26;
        }
        pose.popMatrix();
    }

    private int cardHeight(AbstractClientPlayer p) {
        int h = 13; // Name
        if (healthShow.get() || statusShow.get()) h += 13;
        if (heldItem.get() || armor.get()) h += 14;
        if (coords.get() || look.get() || lastActive.get()) h += 10;
        return h + 3;
    }

    private void drawCard(Minecraft mc, GuiGraphics g, Font font, AbstractClientPlayer p, int x, int y, int w, int h,
                          float alpha, float pt) {
        int nameColor = Theme.fromName(p.getName().getString());
        Draw.rrect(g, x, y, w, h, 5f, Theme.withAlpha(Theme.CARD, alpha));
        Draw.pill(g, x + 1, y + 3, 2, h - 6, Theme.withAlpha(nameColor, 0.9f));

        // Zeile 1: Avatar, Name, Abstand, Pfeil
        Draw.circle(g, x + 10, y + 7, 9f, Theme.withAlpha(nameColor, 0.9f));
        String initial = p.getName().getString().isEmpty() ? "?" : p.getName().getString().substring(0, 1).toUpperCase();
        g.drawString(font, initial, x + 10 - font.width(initial) / 2, y + 3, 0xFF15111F, false);
        double dist = Math.sqrt(p.distanceToSqr(mc.player));
        String d = Math.round(dist) + " m";
        int right = x + w - 6;
        if (arrowShow.get()) {
            Vec3 a = mc.player.getPosition(pt), b = p.getPosition(pt);
            double yawTo = Math.toDegrees(Math.atan2(-(b.x - a.x), b.z - a.z));
            float rel = (float) wrap(yawTo - mc.player.getViewYRot(pt));
            Draw.arrow(g, right - 4, y + 7, rel, 3.5f, Theme.lerp(Theme.MUTED, Theme.TEXT, 0.5f));
            right -= 12;
        }
        g.drawString(font, d, right - font.width(d), y + 3, Theme.MUTED, false);
        String name = font.plainSubstrByWidth(p.getName().getString(), right - font.width(d) - 6 - (x + 22));
        g.drawString(font, name, x + 22, y + 3, p.isInvisible() ? Theme.LILAC : Theme.TEXT, false);
        int cy = y + 13;

        // Zeile 2: Leben + Status-Chips
        if (healthShow.get() || statusShow.get()) {
            int cx = x + 8;
            if (healthShow.get()) {
                float max = Math.max(1f, p.getMaxHealth());
                float frac = Math.max(0f, Math.min(1f, p.getHealth() / max));
                Draw.bar(g, cx, cy + 4, 44, 3, frac, Theme.health(frac), Theme.withAlpha(0xFF000000, 0.5f));
                String hp = Math.round(p.getHealth() + p.getAbsorptionAmount()) + "❤";
                g.drawString(font, hp, cx + 48, cy + 2, Theme.health(frac), false);
                cx += 52 + font.width(hp);
            }
            if (statusShow.get()) {
                boolean first = true;
                for (Chip c : chips(mc, p)) {
                    String text = c.text();
                    int room = x + w - 4 - cx;
                    if (font.width(text) + 8 > room) {
                        // Der wichtigste Status wird notfalls gekuerzt, weitere nur wenn sie ganz passen
                        if (!first || room < 30) break;
                        text = font.plainSubstrByWidth(text, room - 8 - font.width("…")).stripTrailing() + "…";
                    }
                    int cw = Draw.chip(g, font, cx, cy + 1, text, c.color(), 1f);
                    cx += cw + 3;
                    first = false;
                }
            }
            cy += 13;
        }

        // Zeile 3: gehaltenes Item + Ruestung als Icons
        if (heldItem.get() || armor.get()) {
            int cx = x + 8;
            if (armor.get()) {
                EquipmentSlot[] slots = { EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET };
                int ax = x + w - 6 - 4 * 13;
                for (EquipmentSlot slot : slots) {
                    ItemStack st = p.getItemBySlot(slot);
                    if (st.isEmpty()) Draw.rrect(g, ax + 2, cy + 2, 9, 9, 2f, Theme.withAlpha(Theme.CHIP, 0.8f));
                    else smallItem(g, st, ax, cy);
                    ax += 13;
                }
            }
            if (heldItem.get()) {
                ItemStack held = p.getMainHandItem();
                if (!held.isEmpty()) {
                    smallItem(g, held, cx, cy);
                    int maxW = (armor.get() ? x + w - 6 - 4 * 13 - 4 : x + w - 6) - (cx + 15);
                    String n = font.plainSubstrByWidth(held.getHoverName().getString(), maxW);
                    g.drawString(font, n, cx + 15, cy + 3, Theme.MUTED, false);
                } else {
                    g.drawString(font, "leere Hand", cx, cy + 3, Theme.FAINT, false);
                }
            }
            cy += 14;
        }

        // Zeile 4: Kleingedrucktes
        if (coords.get() || look.get() || lastActive.get()) {
            StringBuilder sb = new StringBuilder();
            if (coords.get()) sb.append(p.getBlockX()).append(' ').append(p.getBlockY()).append(' ').append(p.getBlockZ());
            if (look.get()) {
                if (!sb.isEmpty()) sb.append(" · ");
                sb.append("schaut ").append(directionName(Direction.fromYRot(p.getYRot())));
            }
            if (lastActive.get()) {
                if (!sb.isEmpty()) sb.append(" · ");
                sb.append("aktiv ").append(activeText(p.getUUID()));
            }
            g.drawString(font, font.plainSubstrByWidth(sb.toString(), w - 14), x + 8, cy, Theme.FAINT, false);
        }
    }

    /** Ein Item in 3/4-Groesse (12 px). */
    private static void smallItem(GuiGraphics g, ItemStack st, int x, int y) {
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y);
        pose.scale(0.75f, 0.75f);
        g.renderItem(st, 0, 0);
        pose.popMatrix();
    }

    /** Was macht der Spieler gerade? Wichtigstes zuerst. */
    private List<Chip> chips(Minecraft mc, AbstractClientPlayer p) {
        List<Chip> out = new ArrayList<>();
        PlayerMemory.Mining m = PlayerMemory.mining(p.getId());
        if (m != null && mc.level != null) {
            BlockState state = mc.level.getBlockState(m.blockPos());
            // Gerade fertig abgebaut (schon Luft): ohne Blocknamen
            out.add(new Chip(state.isAir() ? "baut ab" : "baut " + state.getBlock().getName().getString() + " ab", Theme.ACCENT));
        }
        if (p.isFallFlying()) out.add(new Chip("Elytra", Theme.SKY));
        if (p.isSleeping()) out.add(new Chip("schläft", Theme.LILAC));
        if (p.isPassenger()) out.add(new Chip("reitet", Theme.LILAC));
        if (p.isSwimming()) out.add(new Chip("schwimmt", Theme.SKY));
        if (p.isBlocking()) out.add(new Chip("blockt", Theme.WARN));
        else if (p.isUsingItem()) {
            ItemStack use = p.getUseItem();
            out.add(new Chip(use.isEmpty() ? "benutzt" : "benutzt " + use.getHoverName().getString(), Theme.WARN));
        }
        if (p.isCrouching()) out.add(new Chip("schleicht", Theme.WARN));
        if (p.isSprinting()) out.add(new Chip("sprintet", Theme.GOOD));
        if (p.isInvisible()) out.add(new Chip("unsichtbar", Theme.LILAC));
        if (out.isEmpty()) {
            Track t = tracks.get(p.getUUID());
            long idle = t == null ? 0 : (now - t.lastChange) / 20;
            if (idle >= 60) out.add(new Chip("AFK", Theme.FAINT));
            else if (idle >= 3) out.add(new Chip("steht", Theme.FAINT));
            else out.add(new Chip("läuft", Theme.GOOD));
        }
        return out;
    }

    private static double wrap(double deg) {
        deg %= 360.0;
        if (deg >= 180.0) deg -= 360.0;
        if (deg < -180.0) deg += 360.0;
        return deg;
    }

    private String activeText(UUID id) {
        Track t = tracks.get(id);
        if (t == null) return "gerade";
        long secs = (now - t.lastChange) / 20;
        if (secs < 2) return "gerade";
        if (secs < 60) return "vor " + secs + " s";
        return "vor " + (secs / 60) + " min";
    }

    private static String directionName(Direction d) {
        return switch (d) {
            case NORTH -> "Norden";
            case SOUTH -> "Süden";
            case EAST -> "Osten";
            case WEST -> "Westen";
            default -> d.getName();
        };
    }
}
