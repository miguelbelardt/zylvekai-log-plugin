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
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Envia eventos do servidor para o bot Zylvekai.
 * Os eventos são enviados em segundo plano, então nunca travam o servidor.
 *
 * Escrito em Java 8 e só com a API básica do Bukkit, para rodar de Minecraft 1.12.2 em diante
 * (Spigot, Paper e derivados).
 */
public class ZylvekaiLog extends JavaPlugin implements Listener {

    private static final int TEMPO_LIMITE_MS = 5000;

    private String url;
    private String token;
    private boolean configurado = false;
    private boolean avisouErro = false;

    // uma fila só: os eventos chegam ao bot na mesma ordem em que aconteceram
    private ExecutorService fila;

    private static class Resposta {
        final int codigo;
        final String corpo;

        Resposta(int codigo, String corpo) {
            this.codigo = codigo;
            this.corpo = corpo;
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        url = getConfig().getString("url", "");
        token = getConfig().getString("token", "");

        if (vazio(token) || token.startsWith("COLE_")) {
            getLogger().warning("Token não configurado. Edite plugins/ZylvekaiLog/config.yml e reinicie.");
            return;
        }

        configurado = true;
        fila = Executors.newSingleThreadExecutor();
        getServer().getPluginManager().registerEvents(this, this);

        enviar("inicio", null, null, false);
        getLogger().info("Enviando o log para o bot.");

        // chat de duas vias: a cada 2 segundos pergunta ao bot se há mensagens novas do Discord
        // (só aparecem se a opção estiver ligada no site)
        if (getConfig().getBoolean("ponte", true)) {
            final String urlMensagens = url.replaceFirst("/evento$", "/mensagens");
            getServer().getScheduler().runTaskTimerAsynchronously(this, new Runnable() {
                @Override
                public void run() {
                    buscarMensagens(urlMensagens);
                }
            }, 60L, 40L);
        }

        // controle pelo Discord (/minecraft parar e /minecraft comando): só funciona se estiver
        // ligado no site, e SEMPRE exige que o jogador vinculado seja OP aqui no servidor
        if (getConfig().getBoolean("controle", true)) {
            final String urlAcoes = url.replaceFirst("/evento$", "/acoes");
            getServer().getScheduler().runTaskTimerAsynchronously(this, new Runnable() {
                @Override
                public void run() {
                    buscarAcoes(urlAcoes);
                }
            }, 80L, 40L);
        }
    }

    @Override
    public void onDisable() {
        if (!configurado) return;

        // aqui o servidor já está parando: envia direto (rápido, com limite de tempo)
        enviar("parada", null, null, true);

        if (fila != null) fila.shutdown();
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
    public void aoFalar(AsyncPlayerChatEvent e) {
        enviar("chat", e.getPlayer().getName(), e.getMessage(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void aoMorrer(PlayerDeathEvent e) {
        String msg = e.getDeathMessage();
        enviar("morte", e.getEntity().getName(), vazio(msg) ? e.getEntity().getName() + " morreu." : msg, false);
    }

    // conquistas existem a partir da 1.12; em versões sem esse evento o plugin só não avisa conquistas
    @EventHandler(priority = EventPriority.MONITOR)
    public void aoConquistar(PlayerAdvancementDoneEvent e) {
        String chave = e.getAdvancement().getKey().getKey(); // ex.: story/mine_diamond
        if (chave.startsWith("recipes/")) return;             // receitas não contam

        String nome = chave.substring(chave.lastIndexOf('/') + 1).replace('_', ' ');
        enviar("conquista", e.getPlayer().getName(), capitalizar(nome), false);
    }

    private static boolean vazio(String s) {
        return s == null || s.trim().isEmpty();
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
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static String lerTudo(InputStream in) throws Exception {
        ByteArrayOutputStream saida = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int n;
        while ((n = in.read(buffer)) > 0) saida.write(buffer, 0, n);
        return new String(saida.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Faz uma requisição HTTP (bloqueante: chame sempre fora da thread principal). */
    private Resposta requisitar(String metodo, String endereco, String corpo) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(endereco).openConnection();

        try {
            c.setRequestMethod(metodo);
            c.setConnectTimeout(TEMPO_LIMITE_MS);
            c.setReadTimeout(TEMPO_LIMITE_MS);
            c.setRequestProperty("Authorization", "Bearer " + token);

            if (corpo != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                OutputStream o = c.getOutputStream();
                try {
                    o.write(corpo.getBytes(StandardCharsets.UTF_8));
                } finally {
                    o.close();
                }
            }

            int codigo = c.getResponseCode();
            InputStream in = codigo >= 400 ? c.getErrorStream() : c.getInputStream();
            String texto = "";

            if (in != null) {
                try {
                    texto = lerTudo(in);
                } finally {
                    in.close();
                }
            }

            return new Resposta(codigo, texto);
        } finally {
            c.disconnect();
        }
    }

    private void enviar(final String tipo, String jogador, String texto, boolean esperar) {
        final String corpo = "{\"tipo\":" + json(tipo) + ",\"jogador\":" + json(jogador) + ",\"texto\":" + json(texto) + "}";

        final Runnable envio = new Runnable() {
            @Override
            public void run() {
                try {
                    Resposta r = requisitar("POST", url, corpo);
                    if (r.codigo == 401) avisar("Token recusado pelo bot. Gere um novo no site e atualize o config.yml.");
                } catch (Exception ex) {
                    avisar("Não consegui falar com o bot: " + ex.getMessage());
                }
            }
        };

        if (esperar) {
            envio.run();
            return;
        }

        try {
            fila.execute(envio);
        } catch (Exception ex) {
            avisar("Falha ao enviar: " + ex.getMessage());
        }
    }

    // /vincular: pede um código ao bot; a pessoa usa esse código no Discord (/minecraft vincular)
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!cmd.getName().equalsIgnoreCase("vincular")) return false;

        if (!(sender instanceof Player)) {
            sender.sendMessage("Só jogadores podem usar este comando.");
            return true;
        }

        final Player p = (Player) sender;

        if (!configurado) {
            p.sendMessage("\u00a7cO plugin ainda não está configurado (falta o token no config.yml).");
            return true;
        }

        final String corpo = "{\"jogador\":" + json(p.getName()) + ",\"uuid\":" + json(p.getUniqueId().toString()) + "}";
        final String endereco = url.replaceFirst("/evento$", "/vincular");

        getServer().getScheduler().runTaskAsynchronously(this, new Runnable() {
            @Override
            public void run() {
                String resultado;

                try {
                    Resposta r = requisitar("POST", endereco, corpo);

                    if (r.codigo == 200) {
                        String[] partes = r.corpo.trim().split("\t");
                        String codigo = partes[0];
                        String minutos = partes.length > 1 ? partes[1] : "10";
                        resultado = "\u00a7aSeu código: \u00a7e\u00a7l" + codigo
                                + "\n\u00a77No Discord, use \u00a7f/minecraft vincular codigo:" + codigo
                                + "\u00a77 em até " + minutos + " minutos.";
                    } else if (r.codigo == 429) {
                        resultado = "\u00a7cMuitos pedidos agora. Tente de novo em instantes.";
                    } else {
                        resultado = "\u00a7cNão foi possível gerar o código (erro " + r.codigo + ").";
                    }
                } catch (Exception ex) {
                    resultado = "\u00a7cNão consegui falar com o bot agora. Tente de novo em instantes.";
                }

                final String msg = resultado;

                // mandar mensagem ao jogador precisa ser feito na thread principal do servidor
                getServer().getScheduler().runTask(ZylvekaiLog.this, new Runnable() {
                    @Override
                    public void run() {
                        p.sendMessage(msg);
                    }
                });
            }
        });

        return true;
    }

    private void buscarMensagens(String urlMensagens) {
        try {
            Resposta r = requisitar("GET", urlMensagens, null);

            if (r.codigo == 401) {
                avisar("Token recusado pelo bot. Gere um novo no site e atualize o config.yml.");
                return;
            }

            if (r.codigo != 200 || vazio(r.corpo)) return;

            for (String linha : r.corpo.split("\n")) {
                int i = linha.indexOf('\t');
                if (i < 0) continue;

                final String autor = linha.substring(0, i);
                final String texto = linha.substring(i + 1);

                // enviar ao chat precisa ser feito na thread principal do servidor
                getServer().getScheduler().runTask(this, new Runnable() {
                    @Override
                    public void run() {
                        getServer().broadcastMessage("\u00a79[Discord] \u00a7f" + autor + "\u00a77: \u00a7f" + texto);
                    }
                });
            }
        } catch (Exception ex) {
            avisar("Não consegui buscar mensagens do Discord: " + ex.getMessage());
        }
    }

    // ---------- controle pelo Discord ----------

    private void buscarAcoes(final String urlAcoes) {
        try {
            Resposta r = requisitar("GET", urlAcoes, null);

            if (r.codigo != 200 || vazio(r.corpo)) return;

            for (String linha : r.corpo.split("\n")) {
                String[] p = linha.split("\t", 4);
                if (p.length < 3) continue;

                final String id = p[0];
                final String uuid = p[1];
                final String tipo = p[2];
                final String texto = p.length > 3 ? p[3] : "";

                // executar comandos precisa ser feito na thread principal do servidor
                getServer().getScheduler().runTask(this, new Runnable() {
                    @Override
                    public void run() {
                        executar(urlAcoes, id, uuid, tipo, texto);
                    }
                });
            }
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
            getServer().getScheduler().runTaskLater(this, new Runnable() {
                @Override
                public void run() {
                    getServer().shutdown();
                }
            }, 100L);
            return;
        }

        if (tipo.equals("comando") && !vazio(texto)) {
            getLogger().info(nome + " executou pelo Discord: /" + texto);
            boolean ok = getServer().dispatchCommand(getServer().getConsoleSender(), texto);
            responder(urlAcoes, id, ok, ok ? "Comando executado." : "Comando desconhecido ou não pôde ser executado.");
            return;
        }

        responder(urlAcoes, id, false, "Ação desconhecida.");
    }

    private void responder(final String urlAcoes, String id, boolean ok, String mensagem) {
        final String corpo = "{\"id\":" + json(id) + ",\"ok\":" + ok + ",\"mensagem\":" + json(mensagem) + "}";

        try {
            fila.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        requisitar("POST", urlAcoes, corpo);
                    } catch (Exception ex) {
                        avisar("Não consegui responder ao bot: " + ex.getMessage());
                    }
                }
            });
        } catch (Exception ex) {
            avisar("Falha ao responder: " + ex.getMessage());
        }
    }

    // avisa no console só uma vez, para não encher o log
    private void avisar(String msg) {
        if (avisouErro) return;
        avisouErro = true;
        getLogger().warning(msg);
    }
}
