package de.tiers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TiersClient implements ClientModInitializer {
    private record Site(String name, String url) {}

    // %s = UUID ohne Bindestriche. Neue Seiten mit gleichem Datenformat einfach hier ergaenzen.
    private static final List<Site> SITES = List.of(
            new Site("MCTiers", "https://mctiers.com/api/v2/profile/%s"),
            new Site("PvPTiers", "https://pvptiers.com/api/profile/%s"),
            new Site("SubTiers", "https://subtiers.net/api/v2/profile/%s"));

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build();

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommandManager.literal("tiers").then(
                        ClientCommandManager.argument("name", StringArgumentType.word()).executes(context -> {
                            lookup(StringArgumentType.getString(context, "name"));
                            return 1;
                        }))));
    }

    private static CompletableFuture<HttpResponse<String>> get(String url) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("User-Agent", "TiersLookup/1.0").build();
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void say(Component text) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) mc.player.displayClientMessage(text, false);
        });
    }

    private static Component line(String text, ChatFormatting color) {
        return Component.literal(text).withStyle(color);
    }

    private static void lookup(String name) {
        if (!name.matches("[A-Za-z0-9_]{1,16}")) {
            say(line("Ungueltiger Name", ChatFormatting.RED));
            return;
        }
        say(line("Suche Tiers von " + name + "...", ChatFormatting.GRAY));
        get("https://api.mojang.com/users/profiles/minecraft/" + name).whenComplete((res, err) -> {
            if (err != null || res.statusCode() != 200) {
                say(line(err == null && res.statusCode() == 404 ? "Diesen Spieler gibt es nicht"
                        : "Mojang nicht erreichbar", ChatFormatting.RED));
                return;
            }
            try {
                String uuid = JsonParser.parseString(res.body()).getAsJsonObject().get("id").getAsString();
                for (Site site : SITES) ask(site, name, uuid);
                askMcpvp(name);
                askNova(name, uuid);
            } catch (RuntimeException e) {
                say(line("Ungueltige Antwort von Mojang", ChatFormatting.RED));
            }
        });
    }

    private static void ask(Site site, String player, String uuid) {
        get(String.format(site.url(), uuid)).whenComplete((res, err) -> {
            String head = site.name() + " (" + player + "): ";
            if (err != null) {
                say(line(head + "nicht erreichbar", ChatFormatting.RED));
            } else if (res.statusCode() == 404) {
                say(line(head + "kein Eintrag", ChatFormatting.GRAY));
            } else if (res.statusCode() != 200) {
                say(line(head + "Fehler " + res.statusCode(), ChatFormatting.RED));
            } else {
                try {
                    String tiers = format(JsonParser.parseString(res.body()).getAsJsonObject());
                    say(Component.empty().append(line(head, ChatFormatting.GOLD))
                            .append(line(tiers.isEmpty() ? "nicht gerankt" : tiers, ChatFormatting.WHITE)));
                } catch (RuntimeException e) {
                    say(line(head + "unbekanntes Format", ChatFormatting.RED));
                }
            }
        });
    }

    // MCPvP hat keine Schnittstelle: die oeffentliche Profilseite wird ausgelesen.
    private static final Pattern KIT = Pattern.compile("alt=\"([^\"]+?) kit icon\"[^>]*>");
    private static final Pattern TIER = Pattern.compile("(?:HT|MT|LT|ST)[1-6]|\\?\\?\\?");

    private static void askMcpvp(String player) {
        get("https://www.mcpvp.com/@" + player).whenComplete((res, err) -> {
            String head = "MCPvP (" + player + "): ";
            if (err != null) {
                say(line(head + "nicht erreichbar", ChatFormatting.RED));
            } else if (res.statusCode() == 404) {
                say(line(head + "kein Eintrag", ChatFormatting.GRAY));
            } else if (res.statusCode() != 200) {
                say(line(head + "Fehler " + res.statusCode(), ChatFormatting.RED));
            } else {
                String tiers = readPage(res.body());
                say(Component.empty().append(line(head, ChatFormatting.GOLD))
                        .append(line(tiers.isEmpty() ? "keine Tiers gefunden" : tiers, ChatFormatting.WHITE)));
            }
        });
    }

    /** Nach jedem Kit-Symbol steht der Tier als Text; "???" (gerade ohne Tier) wird ausgelassen. */
    private static String readPage(String html) {
        Map<String, String> found = new TreeMap<>();
        Matcher kit = KIT.matcher(html);
        while (kit.find()) {
            String rest = html.substring(kit.end(), Math.min(html.length(), kit.end() + 600));
            int next = rest.indexOf("<img");
            if (next >= 0) rest = rest.substring(0, next);
            Matcher tier = TIER.matcher(rest.replaceAll("<[^>]*>", " "));
            if (tier.find() && !tier.group().equals("???")) found.putIfAbsent(kit.group(1), tier.group());
        }
        List<String> parts = new ArrayList<>();
        found.forEach((mode, tier) -> parts.add(mode + " " + tier));
        return String.join(", ", parts);
    }

    // NovaTiers liefert nur eine Gesamtliste (ca. 3 MB): 30 Minuten zwischenspeichern.
    private static CompletableFuture<JsonArray> nova;
    private static long novaTime;

    private static synchronized CompletableFuture<JsonArray> novaList() {
        if (nova == null || nova.isCompletedExceptionally() || System.currentTimeMillis() - novaTime > 30 * 60 * 1000) {
            novaTime = System.currentTimeMillis();
            nova = get("https://www.novatiers.com/users").thenApply(res -> {
                if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
                return JsonParser.parseString(res.body()).getAsJsonArray();
            });
        }
        return nova;
    }

    private static void askNova(String player, String uuid) {
        String head = "NovaTiers (" + player + "): ";
        novaList().thenAccept(list -> {
            Map<String, String> found = new TreeMap<>();
            for (JsonElement element : list) {
                JsonObject user = element.getAsJsonObject();
                // UUIDs stehen in der Liste mal mit, mal ohne Bindestriche
                if (!text(user, "minecraftUuid").replace("-", "").equalsIgnoreCase(uuid)
                        && !text(user, "minecraftUsername").equalsIgnoreCase(player)) continue;
                JsonObject retired = user.getAsJsonObject("retiredTiers");
                user.getAsJsonObject("tiers").asMap().forEach((mode, tier) -> {
                    boolean old = retired != null && retired.has(mode) && retired.get(mode).getAsBoolean();
                    found.put(mode, (old ? "R" : "") + tier.getAsString());
                });
            }
            List<String> parts = new ArrayList<>();
            found.forEach((mode, tier) -> parts.add(mode + " " + tier));
            say(Component.empty().append(line(head, ChatFormatting.GOLD))
                    .append(line(parts.isEmpty() ? "nicht gerankt" : String.join(", ", parts), ChatFormatting.WHITE)));
        }).exceptionally(e -> {
            say(line(head + "nicht abrufbar", ChatFormatting.RED));
            return null;
        });
    }

    private static String text(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    /** rankings: { "sword": { "tier": 3, "pos": 0 (High) | 1 (Low), "retired": false } } */
    private static String format(JsonObject profile) {
        List<String> parts = new ArrayList<>();
        Map<String, com.google.gson.JsonElement> modes = new TreeMap<>(profile.getAsJsonObject("rankings").asMap());
        modes.forEach((mode, value) -> {
            JsonObject r = value.getAsJsonObject();
            boolean retired = r.has("retired") && r.get("retired").getAsBoolean();
            parts.add(mode + " " + (retired ? "R" : "") + (r.get("pos").getAsInt() == 0 ? "HT" : "LT") + r.get("tier").getAsInt());
        });
        return String.join(", ", parts);
    }
}
