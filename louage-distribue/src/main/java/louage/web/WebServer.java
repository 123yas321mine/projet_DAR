package louage.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import louage.jms.NotificationListener;
import louage.model.Trajet;
import louage.rmi.IReservation;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.rmi.Naming;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * Site web du louage : sert la page HTML, appelle le serveur en RMI
 * et pousse les notifications JMS vers le navigateur (Server-Sent Events).
 * Lancer après ActiveMQ et ServeurRMI, puis ouvrir http://localhost:8080
 */
public class WebServer {

    private static IReservation service;
    private static final Map<String, Feed> feeds = new ConcurrentHashMap<>();

    /** Un passager web : son écouteur JMS et ses navigateurs connectés. */
    private static class Feed {
        final List<OutputStream> sinks = new CopyOnWriteArrayList<>();
        NotificationListener listener;
    }

    public static void main(String[] args) throws Exception {
        service = (IReservation) Naming.lookup("rmi://localhost:1099/Reservation");

        HttpServer server = HttpServer.create(new InetSocketAddress(9090), 0);
        server.createContext("/", WebServer::page);
        server.createContext("/api/trajets", WebServer::trajets);
        server.createContext("/api/reserver", WebServer::reserver);
        server.createContext("/api/annuler", WebServer::annuler);
        server.createContext("/api/events", WebServer::events);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("Site web démarré : http://localhost:9090");
    }

    // ---------- pages et API ----------

    private static void page(HttpExchange ex) throws IOException {
        String chemin = ex.getRequestURI().getPath();
        if (!chemin.equals("/") && !chemin.equals("/index.html")) {
            envoyer(ex, 404, "text/plain; charset=utf-8", "Introuvable");
            return;
        }
        try (InputStream in = WebServer.class.getResourceAsStream("/web/index.html")) {
            if (in == null) {
                envoyer(ex, 500, "text/plain; charset=utf-8", "index.html introuvable dans resources/web");
                return;
            }
            envoyer(ex, 200, "text/html; charset=utf-8", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static void trajets(HttpExchange ex) throws IOException {
        try {
            StringBuilder sb = new StringBuilder("[");
            boolean premier = true;
            for (Trajet t : service.rechercherTrajets()) {
                if (!premier) sb.append(",");
                premier = false;
                sb.append("{\"id\":").append(t.getId())
                        .append(",\"depart\":\"").append(echapper(t.getDepart()))
                        .append("\",\"arrivee\":\"").append(echapper(t.getArrivee()))
                        .append("\",\"total\":").append(t.getPlacesTotales())
                        .append(",\"libres\":").append(service.placesLibres(t.getId()))
                        .append("}");
            }
            sb.append("]");
            envoyer(ex, 200, "application/json; charset=utf-8", sb.toString());
        } catch (Exception e) {
            erreur(ex, e);
        }
    }

    private static void reserver(HttpExchange ex) throws IOException {
        try {
            Map<String, String> p = parametres(ex);
            String nom = nomValide(p.get("nom"));
            int trajet = Integer.parseInt(p.get("trajet"));
            int id = service.reserverPlace(trajet, nom);
            envoyer(ex, 200, "application/json; charset=utf-8", "{\"id\":" + id + "}");
        } catch (Exception e) {
            erreur(ex, e);
        }
    }

    private static void annuler(HttpExchange ex) throws IOException {
        try {
            Map<String, String> p = parametres(ex);
            int id = Integer.parseInt(p.get("id"));
            boolean ok = service.annulerReservation(id);
            envoyer(ex, 200, "application/json; charset=utf-8", "{\"ok\":" + ok + "}");
        } catch (Exception e) {
            erreur(ex, e);
        }
    }

    /** Flux de notifications (Server-Sent Events) pour un passager. */
    private static void events(HttpExchange ex) throws IOException {
        try {
            String nom = nomValide(parametres(ex).get("nom"));
            Feed f = feeds.computeIfAbsent(nom, n -> new Feed());
            synchronized (f) {
                if (f.listener == null) {
                    f.listener = new NotificationListener(nom, texte -> diffuser(f, texte));
                    f.listener.demarrer();   // abonnement au Topic + Queue (via JNDI)
                }
            }
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, 0);
            OutputStream os = ex.getResponseBody();
            os.write(": connecte\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
            f.sinks.add(os);   // la connexion reste ouverte
        } catch (Exception e) {
            erreur(ex, e);
        }
    }

    private static void diffuser(Feed f, String texte) {
        byte[] data = ("data: " + texte.replace("\n", " ") + "\n\n").getBytes(StandardCharsets.UTF_8);
        for (OutputStream sink : f.sinks) {
            try {
                synchronized (sink) {
                    sink.write(data);
                    sink.flush();
                }
            } catch (IOException e) {
                f.sinks.remove(sink);   // navigateur fermé
            }
        }
    }

    // ---------- utilitaires ----------

    private static Map<String, String> parametres(HttpExchange ex) throws IOException {
        Map<String, String> m = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String paire : q.split("&")) {
            String[] kv = paire.split("=", 2);
            String cle = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
            String val = kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "";
            m.put(cle, val);
        }
        return m;
    }

    /** Évite les apostrophes dans le nom : il sert dans le sélecteur JMS. */
    private static String nomValide(String nom) {
        if (nom == null) throw new IllegalArgumentException("Nom manquant");
        String propre = nom.replaceAll("[^\\p{L}\\p{N}_ -]", "").trim();
        if (propre.isEmpty()) throw new IllegalArgumentException("Nom invalide");
        return propre;
    }

    private static String echapper(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void erreur(HttpExchange ex, Exception e) throws IOException {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        envoyer(ex, 500, "application/json; charset=utf-8", "{\"erreur\":\"" + echapper(msg) + "\"}");
    }

    private static void envoyer(HttpExchange ex, int code, String type, String corps) throws IOException {
        byte[] data = corps.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
    }
}