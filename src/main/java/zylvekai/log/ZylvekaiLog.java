package zylvekai.log;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * Envia eventos do servidor para o bot Zylvekai.
 * Os eventos são enviados em segundo plano, então nunca travam o servidor.
 */
public class ZylvekaiLog extends JavaPlugin implements Listener {

    private HttpClient http;
    private String url;
    private String token;
    private boolean avisouErro = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        url = getConfig().getString("url", "");
        token = getConfig().getString("token", "");

        if (token == null || token.isBlank() || token.startsWith("COLE_")) {
            getLogger().warning("Token não configurado. Edite plugins/ZylvekaiLog/config.yml e reinicie.");
            return;
        }

        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        getServer().getPluginManager().registerEvents(this, this);

        enviar("inicio", null, null, false);
        getLogger().info("Enviando o log para o bot.");

        // chat de duas vias: a cada 2 segundos pergunta ao bot se há mensagens novas do Discord
        // (só aparecem se a opção estiver ligada no site)
        if (getConfig().getBoolean("ponte", true)) {
            final String urlMensagens = url.replaceFirst("/evento$", "/mensagens");
            getServer().getScheduler().runTaskTimerAsynchronously(this, () -> buscarMensagens(urlMensagens), 60L, 40L);
        }
    }

    @Override
    public void onDisable() {
        // aqui o servidor já está parando: envia direto (rápido, com limite de tempo)
        if (http != null) enviar("parada", null, null, true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void aoEntrar(PlayerJoinEvent e) {
        enviar("entrada", e.getPlayer().getName(), null, false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void aoSair(PlayerQuitEvent e) {
        enviar("saida", e.getPlayer().getName(), null, false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    @SuppressWarnings("deprecation")
    public void aoFalar(AsyncPlayerChatEvent e) {
        enviar("chat", e.getPlayer().getName(), e.getMessage(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    @SuppressWarnings("deprecation")
    public void aoMorrer(PlayerDeathEvent e) {
        String msg = e.getDeathMessage();
        enviar("morte", e.getEntity().getName(), msg == null || msg.isBlank() ? e.getEntity().getName() + " morreu." : msg, false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void aoConquistar(PlayerAdvancementDoneEvent e) {
        String chave = e.getAdvancement().getKey().getKey(); // ex.: story/mine_diamond
        if (chave.startsWith("recipes/")) return;             // receitas não contam

        String nome = chave.substring(chave.lastIndexOf('/') + 1).replace('_', ' ');
        enviar("conquista", e.getPlayer().getName(), capitalizar(nome), false);
    }

    private static String capitalizar(String t) {
        StringBuilder sb = new StringBuilder();
        for (String p : t.split(" ")) {
            if (p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(p.substring(0, 1).toUpperCase(Locale.ROOT)).append(p.substring(1));
        }
        return sb.toString();
    }

    private static String json(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    private void enviar(String tipo, String jogador, String texto, boolean esperar) {
        String corpo = "{\"tipo\":" + json(tipo) + ",\"jogador\":" + json(jogador) + ",\"texto\":" + json(texto) + "}";

        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(corpo))
                .build();

        try {
            if (esperar) {
                http.send(req, HttpResponse.BodyHandlers.discarding());
                return;
            }

            http.sendAsync(req, HttpResponse.BodyHandlers.discarding()).whenComplete((r, erro) -> {
                if (erro != null) avisar("Não consegui falar com o bot: " + erro.getMessage());
                else if (r.statusCode() == 401) avisar("Token recusado pelo bot. Gere um novo no site e atualize o config.yml.");
            });
        } catch (Exception ex) {
            avisar("Falha ao enviar: " + ex.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void buscarMensagens(String urlMensagens) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(urlMensagens))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();

            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (r.statusCode() == 401) {
                avisar("Token recusado pelo bot. Gere um novo no site e atualize o config.yml.");
                return;
            }

            if (r.statusCode() != 200 || r.body().isBlank()) return;

            for (String linha : r.body().split("\n")) {
                int i = linha.indexOf('\t');
                if (i < 0) continue;

                final String autor = linha.substring(0, i);
                final String texto = linha.substring(i + 1);

                // enviar ao chat precisa ser feito na thread principal do servidor
                getServer().getScheduler().runTask(this,
                        () -> getServer().broadcastMessage("\u00a79[Discord] \u00a7f" + autor + "\u00a77: \u00a7f" + texto));
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            avisar("Não consegui buscar mensagens do Discord: " + ex.getMessage());
        }
    }

    // avisa no console só uma vez, para não encher o log
    private void avisar(String msg) {
        if (avisouErro) return;
        avisouErro = true;
        getLogger().warning(msg);
    }
}
