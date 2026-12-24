package zylvekai.log;

import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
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
import java.util.UUID;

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

        // controle pelo Discord (/minecraft parar e /minecraft comando): só funciona se estiver
        // ligado no site, e SEMPRE exige que o jogador vinculado seja OP aqui no servidor
        if (getConfig().getBoolean("controle", true)) {
            final String urlAcoes = url.replaceFirst("/evento$", "/acoes");
            getServer().getScheduler().runTaskTimerAsynchronously(this, () -> buscarAcoes(urlAcoes), 80L, 40L);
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

    // /vincular: pede um código ao bot; a pessoa usa esse código no Discord (/minecraft vincular)
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!cmd.getName().equalsIgnoreCase("vincular")) return false;

        if (!(sender instanceof Player p)) {
            sender.sendMessage("Só jogadores podem usar este comando.");
            return true;
        }

        if (http == null) {
            p.sendMessage("\u00a7cO plugin ainda não está configurado (falta o token no config.yml).");
            return true;
        }

        String corpo = "{\"jogador\":" + json(p.getName()) + ",\"uuid\":" + json(p.getUniqueId().toString()) + "}";

        HttpRequest req = HttpRequest.newBuilder(URI.create(url.replaceFirst("/evento$", "/vincular")))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(corpo))
                .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).whenComplete((r, erro) -> {
            final String msg;

            if (erro != null) {
                msg = "\u00a7cNão consegui falar com o bot agora. Tente de novo em instantes.";
            } else if (r.statusCode() == 200) {
                String[] partes = r.body().trim().split("\t");
                String codigo = partes[0];
                String minutos = partes.length > 1 ? partes[1] : "10";
                msg = "\u00a7aSeu código: \u00a7e\u00a7l" + codigo
                        + "\n\u00a77No Discord, use \u00a7f/minecraft vincular codigo:" + codigo
                        + "\u00a77 em até " + minutos + " minutos.";
            } else if (r.statusCode() == 429) {
                msg = "\u00a7cMuitos pedidos agora. Tente de novo em instantes.";
            } else {
                msg = "\u00a7cNão foi possível gerar o código (erro " + r.statusCode() + ").";
            }

            getServer().getScheduler().runTask(this, () -> p.sendMessage(msg));
        });

        return true;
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

    // ---------- controle pelo Discord ----------

    private void buscarAcoes(String urlAcoes) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(urlAcoes))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();

            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (r.statusCode() != 200 || r.body().isBlank()) return;

            for (String linha : r.body().split("\n")) {
                String[] p = linha.split("\t", 4);
                if (p.length < 3) continue;

                final String id = p[0];
                final String uuid = p[1];
                final String tipo = p[2];
                final String texto = p.length > 3 ? p[3] : "";

                // executar comandos precisa ser feito na thread principal do servidor
                getServer().getScheduler().runTask(this, () -> executar(urlAcoes, id, uuid, tipo, texto));
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            avisar("Não consegui buscar ações do Discord: " + ex.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void executar(String urlAcoes, String id, String uuidSemTracos, String tipo, String texto) {
        UUID uuid;

        try {
            uuid = UUID.fromString(uuidSemTracos.replaceFirst(
                    "(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{12})", "$1-$2-$3-$4-$5"));
        } catch (Exception e) {
            responder(urlAcoes, id, false, "Jogador inválido.");
            return;
        }

        OfflinePlayer jogador = getServer().getOfflinePlayer(uuid);
        String nome = jogador.getName() != null ? jogador.getName() : uuidSemTracos;

        // a checagem que importa: o jogador vinculado precisa ser OP AQUI, não só no Discord
        if (!jogador.isOp()) {
            getLogger().warning(nome + " tentou usar o controle pelo Discord, mas não é OP.");
            responder(urlAcoes, id, false, "Você não é OP neste servidor do Minecraft.");
            return;
        }

        if (tipo.equals("parar")) {
            getLogger().info(nome + " pediu para parar o servidor pelo Discord.");
            getServer().broadcastMessage("\u00a7c[Discord] \u00a7f" + nome + "\u00a7c está parando o servidor em 5 segundos.");
            responder(urlAcoes, id, true, "O servidor vai parar em 5 segundos.");
            getServer().getScheduler().runTaskLater(this, () -> getServer().shutdown(), 100L);
            return;
        }

        if (tipo.equals("comando") && !texto.isBlank()) {
            getLogger().info(nome + " executou pelo Discord: /" + texto);
            boolean ok = getServer().dispatchCommand(getServer().getConsoleSender(), texto);
            responder(urlAcoes, id, ok, ok ? "Comando executado." : "Comando desconhecido ou não pôde ser executado.");
            return;
        }

        responder(urlAcoes, id, false, "Ação desconhecida.");
    }

    private void responder(String urlAcoes, String id, boolean ok, String mensagem) {
        String corpo = "{\"id\":" + json(id) + ",\"ok\":" + ok + ",\"mensagem\":" + json(mensagem) + "}";

        HttpRequest req = HttpRequest.newBuilder(URI.create(urlAcoes))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(corpo))
                .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.discarding());
    }

    // avisa no console só uma vez, para não encher o log
    private void avisar(String msg) {
        if (avisouErro) return;
        avisouErro = true;
        getLogger().warning(msg);
    }
}
