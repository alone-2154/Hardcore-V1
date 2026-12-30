package noxeryn;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class ChatVote implements ClientModInitializer {
    record Event(String name, boolean helpful, List<String> commands) {}

    // %p = اسم اللاعب. ولا حدث فيهم بيكسر بلوكات أو بيعمل ضرر
    static final List<Event> EVENTS = List.of(
        new Event("صوت كريبر وهمي", false, List.of("execute at %p run playsound minecraft:entity.creeper.primed hostile %p ~ ~ ~ 1 1")),
        new Event("ضلمة ١٠ ثواني", false, List.of("effect give %p minecraft:darkness 10 0 true")),
        new Event("جيش فراخ", false, Collections.nCopies(8, "execute at %p run summon minecraft:chicken ~ ~1 ~")),
        new Event("تقل في الحركة", false, List.of("effect give %p minecraft:slowness 8 0 true")),
        new Event("جوع خفيف", false, List.of("effect give %p minecraft:hunger 8 0 true")),
        new Event("هدية أكل", true, List.of("give %p minecraft:bread 5")),
        new Event("هدية مشاعل", true, List.of("give %p minecraft:torch 16")),
        new Event("هدية حديد", true, List.of("give %p minecraft:iron_ingot 3")),
        new Event("سرعة ٢٠ ثانية", true, List.of("effect give %p minecraft:speed 20 0 true")),
        new Event("علاج", true, List.of("effect give %p minecraft:regeneration 6 0 true")),
        new Event("صوت TNT وهمي", false, List.of("execute at %p run playsound minecraft:entity.tnt.primed hostile %p ~ ~ ~ 1 1")),
        new Event("صرخة إندرمان", false, List.of("execute at %p run playsound minecraft:entity.enderman.scream hostile %p ~ ~ ~ 1 1")),
        new Event("صرخة غاست", false, List.of("execute at %p run playsound minecraft:entity.ghast.scream hostile %p ~ ~ ~ 1 1")),
        new Event("زومبي وهمي", false, List.of("execute at %p run playsound minecraft:entity.zombie.ambient hostile %p ~ ~ ~ 1 1")),
        new Event("رسالة: وراك!", false, List.of("title %p title \"وراك!\"")),
        new Event("دوخة", false, List.of("effect give %p minecraft:nausea 8 0 true")),
        new Event("إيدك تقيلة", false, List.of("effect give %p minecraft:mining_fatigue 10 0 true")),
        new Event("إنت منوّر", false, List.of("effect give %p minecraft:glowing 30 0 true")),
        new Event("جيش خنازير", false, Collections.nCopies(6, "execute at %p run summon minecraft:pig ~ ~1 ~")),
        new Event("خفافيش", false, Collections.nCopies(6, "execute at %p run summon minecraft:bat ~ ~1 ~")),
        new Event("جيش أرانب", false, Collections.nCopies(8, "execute at %p run summon minecraft:rabbit ~ ~1 ~")),
        new Event("رؤية ليلية", true, List.of("effect give %p minecraft:night_vision 60 0 true")),
        new Event("سرعة تكسير", true, List.of("effect give %p minecraft:haste 30 0 true")),
        new Event("نط عالي", true, List.of("effect give %p minecraft:jump_boost 20 0 true")),
        new Event("قلوب زيادة", true, List.of("effect give %p minecraft:absorption 60 0 true")),
        new Event("مقاومة نار", true, List.of("effect give %p minecraft:fire_resistance 60 0 true")),
        new Event("هدية لحمة", true, List.of("give %p minecraft:cooked_beef 4")),
        new Event("هدية سهام", true, List.of("give %p minecraft:arrow 16")),
        new Event("هدية خشب", true, List.of("give %p minecraft:oak_log 16")),
        new Event("تفاحة دهبية", true, List.of("give %p minecraft:golden_apple 1")),
        new Event("هدية XP", true, List.of("xp add %p 30 points"))
    );

    static final int VOTE_TICKS = 90 * 20, WAIT_TICKS = 10 * 60 * 20;
    final Random random = new Random();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    final Map<String, Integer> votes = new ConcurrentHashMap<>();
    final Properties config = new Properties();
    List<Event> options = List.of();
    boolean running, voting, test;
    int timer;
    String status = "";
    volatile String chatId, pageToken, error = "";
    volatile Instant voteStart = Instant.now();
    volatile boolean fetching;

    @Override
    public void onInitializeClient() {
        loadConfig();
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("chatvote", "menu"), (g, delta) -> draw(g));
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
            literal("cv")
                .then(literal("start").executes(c -> { running = true; test = false; startVote(); return 1; }))
                .then(literal("test").executes(c -> { running = true; test = true; startVote(); return 1; }))
                .then(literal("stop").executes(c -> { running = false; voting = false; return 1; }))
                .then(literal("reload").executes(c -> { loadConfig(); chatId = null; pageToken = null; return 1; }))
        ));
    }

    static LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) {
        return LiteralArgumentBuilder.literal(name);
    }

    void loadConfig() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("chatvote.properties");
        try {
            if (!Files.exists(file)) Files.writeString(file, "apiKey=\nvideoId=\n");
            config.clear();
            try (var reader = Files.newBufferedReader(file)) { config.load(reader); }
        } catch (Exception e) { error = "مشكلة في ملف الإعدادات"; }
    }

    void startVote() {
        List<Event> good = new ArrayList<>(EVENTS.stream().filter(Event::helpful).toList());
        List<Event> bad = new ArrayList<>(EVENTS.stream().filter(e -> !e.helpful()).toList());
        Collections.shuffle(good, random);
        Collections.shuffle(bad, random);
        List<Event> picked = new ArrayList<>(good.subList(0, 2));
        picked.addAll(bad.subList(0, 3));
        Collections.shuffle(picked, random);
        options = picked;
        votes.clear();
        error = "";
        voteStart = Instant.now();
        voting = true;
        timer = VOTE_TICKS;
    }

    // الأمان: مفيش أحداث ودمك قليل أو وإنت بره الـ Overworld
    boolean unsafe(Minecraft mc) {
        return mc.player.getHealth() < 10 || mc.player.level().dimension() != Level.OVERWORLD;
    }

    void tick(Minecraft mc) {
        if (!running || mc.player == null || mc.getSingleplayerServer() == null || mc.isPaused()) return;
        if (unsafe(mc)) { voting = false; timer = 200; status = "التصويت واقف للأمان"; return; }
        status = "";
        if (--timer > 0) {
          if (voting && (timer % 100 == 0 || timer == 20)) {
                if (test) votes.put("test" + timer, 1 + random.nextInt(5));
                else fetchChat();
            }
            return;
        }
        if (!voting) { startVote(); return; }
        finishVote(mc);
    }

    void finishVote(Minecraft mc) {
        voting = false;
        timer = WAIT_TICKS;
        if (votes.isEmpty()) return;
        int[] count = count();
        int best = 0;
        for (int i = 1; i < 5; i++) if (count[i] > count[best]) best = i;
        Event event = options.get(best);
        var server = mc.getSingleplayerServer();
        UUID id = mc.player.getUUID();
        server.execute(() -> {
            var player = server.getPlayerList().getPlayer(id);
            if (player == null) return;
            for (String command : event.commands())
                server.getCommands().performPrefixedCommand(
                    server.createCommandSourceStack().withSuppressedOutput(),
                    command.replace("%p", player.getScoreboardName()));
        });
        mc.player.sendSystemMessage(Component.literal("الشات اختار: " + event.name()));
    }

    int[] count() {
        int[] count = new int[5];
        votes.values().forEach(v -> count[v - 1]++);
        return count;
    }

    void fetchChat() {
        if (fetching) return;
        String key = config.getProperty("apiKey", "").trim(), video = config.getProperty("videoId", "").trim();
        if (key.isEmpty() || video.isEmpty()) { error = "ناقص apiKey أو videoId"; return; }
        fetching = true;
        Thread.startVirtualThread(() -> {
            try {
                if (chatId == null) {
                    JsonObject v = get("videos?part=liveStreamingDetails&id=" + video + "&key=" + key);
                    chatId = v.getAsJsonArray("items").get(0).getAsJsonObject()
                        .getAsJsonObject("liveStreamingDetails").get("activeLiveChatId").getAsString();
                }
                String url = "liveChat/messages?part=snippet,authorDetails&maxResults=2000&liveChatId=" + chatId + "&key=" + key;
                if (pageToken != null) url += "&pageToken=" + pageToken;
                JsonObject data = get(url);
                pageToken = data.get("nextPageToken").getAsString();
                for (var item : data.getAsJsonArray("items")) {
                    var snippet = item.getAsJsonObject().getAsJsonObject("snippet");
                    if (!snippet.has("displayMessage")) continue;
                    if (Instant.parse(snippet.get("publishedAt").getAsString()).isBefore(voteStart)) continue;
                    int choice = switch (snippet.get("displayMessage").getAsString().trim()) {
                        case "1", "١" -> 1;
                        case "2", "٢" -> 2;
                        case "3", "٣" -> 3;
                        case "4", "٤" -> 4;
                        case "5", "٥" -> 5;
                        default -> 0;
                    };
                    String author = item.getAsJsonObject().getAsJsonObject("authorDetails").get("channelId").getAsString();
                    if (choice > 0) votes.put(author, choice);
                }
                error = "";
            } catch (Exception e) {
                chatId = null;
                pageToken = null;
                error = "مش عارف أقرا الشات، راجع الإعدادات";
            } finally { fetching = false; }
        });
    }

    JsonObject get(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("https://www.googleapis.com/youtube/v3/" + path))
            .timeout(Duration.ofSeconds(10)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) throw new IllegalStateException("HTTP " + response.statusCode());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    static final int W = 170, GOLD = 0xFFFFC83D, PURPLE = 0xFF9B5CFF, WHITE = 0xFFFFFFFF, GRAY = 0xFFB8B8C8;

    void draw(GuiGraphicsExtractor g) {
        if (!running) return;
        boolean list = voting && status.isEmpty();
        int x = g.guiWidth() - W - 6, y = 6, height = list ? 26 + 5 * 17 : 38;
        if (!error.isEmpty()) height += 12;

        // الخلفية وإطار بنفسجي
        g.fill(x - 1, y - 1, x + W + 1, y + height + 1, PURPLE);
        g.fill(x, y, x + W, y + height, 0xE6121218);
        g.fill(x, y, x + W, y + 18, 0xFF2A1B4A);
        right(g, "تصويت الشات", x + W - 6, y + 5, GOLD);

        if (list) {
            left(g, timer / 20 + " ث", x + 6, y + 5, timer < 200 ? 0xFFFF5555 : WHITE);
            g.fill(x, y + 18, x + W * timer / VOTE_TICKS, y + 20, timer < 200 ? 0xFFFF5555 : GOLD);
            int[] count = count();
            int total = Math.max(1, votes.size()), top = Arrays.stream(count).max().orElse(0);
            for (int i = 0; i < 5; i++) {
                int row = y + 23 + i * 17;
                boolean leading = top > 0 && count[i] == top;
                g.fill(x + 3, row, x + W - 3, row + 15, 0xFF23232E);
                // الشريط بيكبر حسب نسبة الأصوات
                g.fill(x + 3, row, x + 3 + (W - 6) * count[i] / total, row + 15, leading ? 0x99B8860B : 0x886A3FB5);
                // مربع الرقم
                g.fill(x + W - 18, row, x + W - 3, row + 15, leading ? GOLD : PURPLE);
                left(g, String.valueOf(i + 1), x + W - 13, row + 4, 0xFF121218);
                right(g, options.get(i).name(), x + W - 23, row + 4, options.get(i).helpful() ? 0xFF7CFF8A : WHITE);
                left(g, String.valueOf(count[i]), x + 7, row + 4, GRAY);
            }
        } else {
            String text = status.isEmpty()
                ? "التصويت الجاي بعد " + timer / 1200 + ":" + String.format("%02d", timer / 20 % 60)
                : status;
            right(g, text, x + W - 6, y + 25, WHITE);
        }
        if (!error.isEmpty()) right(g, error, x + W - 6, y + height - 11, 0xFFFF5555);
    }

    void left(GuiGraphicsExtractor g, String text, int x, int y, int color) {
        g.text(Minecraft.getInstance().font, Component.literal(text), x, y, color);
    }

    void right(GuiGraphicsExtractor g, String text, int x, int y, int color) {
        left(g, text, x - Minecraft.getInstance().font.width(Component.literal(text)), y, color);
    }
}
