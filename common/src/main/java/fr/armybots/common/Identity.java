package fr.armybots.common;

import com.google.common.collect.ImmutableMultimap;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.server.MinecraftServer;

/** Pseudos et skins. names.txt : pseudos imposés. skins.txt : comptes dont on copie le skin. */
public final class Identity {
    private Identity() {}

    private static final Random RANDOM = new Random();
    private static final List<Property> SKINS = new CopyOnWriteArrayList<>();
    private static final List<String> NAMES = new ArrayList<>();
    private static final Set<String> USED = new HashSet<>();

    private static final int WANTED = 500;
    private static final Map<String, Property> ASSIGNED = new HashMap<>();

    public static void load(Path dir) {
        try {
            Files.createDirectories(dir);
            NAMES.clear();
            NAMES.addAll(lines(dir.resolve("names.txt"), "# Un pseudo par ligne (16 caractères maximum)"));
            List<String> accounts = lines(dir.resolve("skins.txt"), "# Un nom de compte Minecraft par ligne : son skin sera utilisé");
            SKINS.clear();
            ASSIGNED.clear();
            Path cache = dir.resolve("skins_cache.txt");
            if (Files.exists(cache)) {
                for (String line : Files.readAllLines(cache)) {
                    String[] p = line.split(" ");
                    if (p.length == 2) SKINS.add(new Property("textures", p[0], p[1]));
                }
            }
            Thread thread = new Thread(() -> {
                download(accounts);
                gallery(cache);
                // Secours si la galerie ne répond pas : quelques comptes publics connus
                if (SKINS.size() < 20) download(List.of("Notch", "jeb_", "Dinnerbone", "Grumm", "Searge", "MHF_Alex", "MHF_Steve",
                        "MHF_Villager", "MHF_Zombie", "MHF_Skeleton", "MHF_Creeper", "MHF_Enderman", "MHF_Blaze", "MHF_Golem"));
                System.out.println("[ArmyBots] " + SKINS.size() + " skins chargés.");
            }, "armybots-skins");
            thread.setDaemon(true);
            thread.start();
        } catch (IOException e) {
            System.err.println("[ArmyBots] Fichiers illisibles : " + e);
        }
    }

    static int skinCount() { return SKINS.size(); }

    /** Galerie publique MineSkin : des skins variés et déjà signés. Gardés en cache pour la suite. */
    private static void gallery(Path cache) {
        HttpClient http = HttpClient.newHttpClient();
        String after = null;
        int failures = 0;
        while (SKINS.size() < WANTED && failures < 8) {
            try {
                JsonObject page = get(http, "https://api.mineskin.org/v2/skins?size=64" + (after == null ? "" : "&after=" + after));
                for (var entry : page.getAsJsonArray("skins")) {
                    if (SKINS.size() >= WANTED || failures >= 8) break;
                    String uuid = entry.getAsJsonObject().get("uuid").getAsString();
                    try {
                        JsonObject data = get(http, "https://api.mineskin.org/v2/skins/" + uuid)
                                .getAsJsonObject("skin").getAsJsonObject("texture").getAsJsonObject("data");
                        String value = data.get("value").getAsString(), signature = data.get("signature").getAsString();
                        Property skin = new Property("textures", value, signature);
                        if (!SKINS.contains(skin)) {
                            SKINS.add(skin);
                            Files.writeString(cache, value + " " + signature + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        }
                        failures = 0;
                    } catch (RuntimeException e) {
                        failures++;
                    }
                    Thread.sleep(2500); // limite de requêtes sans clé
                }
                var next = page.getAsJsonObject("pagination").getAsJsonObject("next");
                if (next == null || !next.has("after")) break;
                after = next.get("after").getAsString();
            } catch (Exception e) {
                System.err.println("[ArmyBots] MineSkin : " + e);
                failures++;
                try { Thread.sleep(10000); } catch (InterruptedException stop) { return; }
            }
        }
    }

    private static List<String> lines(Path file, String header) throws IOException {
        if (!Files.exists(file)) Files.writeString(file, header + "\n");
        return Files.readAllLines(file).stream().map(String::trim).filter(l -> l.matches("[A-Za-z0-9_]{3,16}")).toList();
    }

    /** API officielle de Mojang, en arrière-plan et lentement pour ne pas être bloqué. */
    private static void download(List<String> accounts) {
        HttpClient http = HttpClient.newHttpClient();
        for (String account : accounts) {
            try {
                String id = get(http, "https://api.mojang.com/users/profiles/minecraft/" + account).get("id").getAsString();
                JsonObject skin = get(http, "https://sessionserver.mojang.com/session/minecraft/profile/" + id + "?unsigned=false")
                        .getAsJsonArray("properties").get(0).getAsJsonObject();
                SKINS.add(new Property("textures", skin.get("value").getAsString(), skin.get("signature").getAsString()));
                Thread.sleep(1500);
            } catch (Exception e) {
                System.err.println("[ArmyBots] Skin introuvable pour " + account + " : " + e);
            }
        }
    }

    private static JsonObject get(HttpClient http, String url) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(url)).header("User-Agent", "ArmyBots/0.3").build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " " + url);
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    static String newName(MinecraftServer server) {
        List<String> free = NAMES.stream().filter(n -> !USED.contains(n.toLowerCase()) && server.getPlayerList().getPlayerByName(n) == null).toList();
        if (!free.isEmpty()) return reserve(free.get(RANDOM.nextInt(free.size())));
        String[] a = {"Dark", "Sky", "Frost", "Zen", "Nova", "Kiro", "Lumi", "Vex", "Ash", "Pyro", "Neo", "Milo", "Raven", "Echo", "Taz", "Yuki", "Blaze", "Orion"};
        String[] b = {"", "wolf", "fox", "_", "craft", "ix", "lord", "zzz", "ito", "blade", "er", "shot", "y", "PvP"};
        while (true) {
            String name = a[RANDOM.nextInt(a.length)] + b[RANDOM.nextInt(b.length)]
                    + (RANDOM.nextInt(3) == 0 ? "" : String.valueOf(RANDOM.nextInt(1000)));
            if (RANDOM.nextInt(4) == 0) name = name.toLowerCase();
            if (name.length() >= 3 && name.length() <= 16 && !USED.contains(name.toLowerCase())
                    && server.getPlayerList().getPlayerByName(name) == null) return reserve(name);
        }
    }

    private static String reserve(String name) { USED.add(name.toLowerCase()); return name; }

    static void release(String name) { USED.remove(name.toLowerCase()); ASSIGNED.remove(name); }

    static GameProfile profile(UUID uuid, String name) {
        if (SKINS.isEmpty()) return new GameProfile(uuid, name);
        // Skin différent pour chaque bot tant qu'il en reste ; conservé après un revive
        Property skin = ASSIGNED.computeIfAbsent(name, n -> {
            List<Property> free = new ArrayList<>(SKINS);
            free.removeAll(new HashSet<>(ASSIGNED.values()));
            List<Property> pool = free.isEmpty() ? SKINS : free;
            return pool.get(RANDOM.nextInt(pool.size()));
        });
        return new GameProfile(uuid, name, new PropertyMap(ImmutableMultimap.of("textures", skin)));
    }
}
