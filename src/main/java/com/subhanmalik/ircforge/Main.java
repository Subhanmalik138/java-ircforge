package com.subhanmalik.ircforge;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IrcForge CLI.
 *
 * <pre>
 *   demo                          two in-memory clients against the server core
 *   parse [--json] "&lt;line&gt;"     dissect one wire line
 *   encode COMMAND [params...]    build a wire line
 *   check [file|-]                validate every line of a transcript (CI gate)
 *   serve [--port 6667]           run the TCP server
 *   connect host port nick        interactive client (/join, /msg, /quit, raw)
 * </pre>
 * Exit codes: 0 ok, 1 validation failures in {@code check}, 2 usage/parse error.
 */
public final class Main {

    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            usage();
            System.exit(2);
        }
        int code = switch (args[0]) {
            case "demo" -> demo();
            case "parse" -> parseCommand(args);
            case "encode" -> encodeCommand(args);
            case "check" -> checkCommand(args);
            case "serve" -> serveCommand(args);
            case "connect" -> connectCommand(args);
            case "--help", "-h", "help" -> {
                usage();
                yield 0;
            }
            default -> {
                System.err.println("unknown command: " + args[0]);
                usage();
                yield 2;
            }
        };
        System.exit(code);
    }

    private static void usage() {
        System.out.println("""
                IrcForge — IRC (RFC 2812) codec, client and server

                Usage:
                  ircforge demo                        two in-memory clients, scripted
                  ircforge parse [--json] "<line>"     dissect one wire line
                  ircforge encode COMMAND [params...]  build a wire line
                  ircforge check [file|-]              validate a transcript (exit 1 on errors)
                  ircforge serve [--port 6667]         run the TCP server
                  ircforge connect host port nick      interactive client
                """);
    }

    // ------------------------------------------------------------------- demo

    private static int demo() {
        IrcServer server = new IrcServer();
        Map<Integer, String> labels = new ConcurrentHashMap<>();
        int alice = server.connect();
        int bob = server.connect();
        labels.put(alice, "alice");
        labels.put(bob, "bob");

        String[][] script = {
                {"alice", "NICK alice"},
                {"alice", "USER alice 0 * :Alice Liddell"},
                {"bob", "NICK bob"},
                {"bob", "USER bob 0 * :Bob Builder"},
                {"alice", "JOIN #forge"},
                {"bob", "JOIN #forge"},
                {"alice", "TOPIC #forge :Shipping IrcForge today"},
                {"bob", "PRIVMSG #forge :nice, tests green?"},
                {"alice", "PRIVMSG bob :green. lunch?"},
                {"bob", "NAMES #forge"},
                {"bob", "WHOIS alice"},
                {"alice", "MODE #forge +m"},
                {"bob", "PRIVMSG #forge :can anyone hear me?"},
                {"alice", "MODE #forge +v bob"},
                {"bob", "PRIVMSG #forge :now with voice"},
                {"bob", "QUIT :gone fishing"},
        };
        Map<String, Integer> ids = Map.of("alice", alice, "bob", bob);
        for (String[] step : script) {
            System.out.println(">> " + step[0] + ": " + step[1]);
            for (IrcServer.Outbound out : server.handle(ids.get(step[0]), step[1])) {
                System.out.println("<< " + labels.getOrDefault(out.sessionId(), "?") + ": " + out.line());
            }
        }
        return 0;
    }

    // ------------------------------------------------------------ parse/encode

    private static int parseCommand(String[] args) {
        boolean json = args.length > 1 && args[1].equals("--json");
        int index = json ? 2 : 1;
        if (args.length <= index) {
            System.err.println("parse needs a line argument");
            return 2;
        }
        String line = String.join(" ", List.of(args).subList(index, args.length));
        IrcMessage msg;
        try {
            msg = IrcMessage.parse(line);
        } catch (IrcMessage.ParseException e) {
            System.err.println("parse error: " + e.getMessage());
            return 2;
        }
        if (json) {
            System.out.println(toJson(msg));
        } else {
            if (!msg.tags().isEmpty()) {
                System.out.println("tags:    " + msg.tags());
            }
            if (msg.prefix() != null) {
                System.out.println("prefix:  " + msg.prefix()
                        + " (nick=" + msg.prefixNick() + ", user=" + msg.prefixUser()
                        + ", host=" + msg.prefixHost() + ")");
            }
            System.out.println("command: " + msg.command() + (msg.isNumeric() ? " (numeric)" : ""));
            for (int i = 0; i < msg.params().size(); i++) {
                System.out.println("param[" + i + "]: " + msg.params().get(i));
            }
            System.out.println("wire:    " + msg.toWire());
        }
        return 0;
    }

    private static String toJson(IrcMessage msg) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"tags\":{");
        boolean first = true;
        for (Map.Entry<String, String> e : msg.tags().entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(jsonString(e.getKey())).append(':');
            sb.append(e.getValue() == null ? "null" : jsonString(e.getValue()));
        }
        sb.append("},\"prefix\":").append(msg.prefix() == null ? "null" : jsonString(msg.prefix()));
        sb.append(",\"command\":").append(jsonString(msg.command()));
        sb.append(",\"params\":[");
        for (int i = 0; i < msg.params().size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(jsonString(msg.params().get(i)));
        }
        return sb.append("]}").toString();
    }

    private static String jsonString(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static int encodeCommand(String[] args) {
        if (args.length < 2) {
            System.err.println("encode needs a command");
            return 2;
        }
        try {
            String[] params = List.of(args).subList(2, args.length).toArray(new String[0]);
            System.out.println(IrcMessage.of(args[1], params).toWire());
            return 0;
        } catch (IrcMessage.ParseException e) {
            System.err.println("encode error: " + e.getMessage());
            return 2;
        }
    }

    private static int checkCommand(String[] args) throws IOException {
        List<String> lines;
        if (args.length < 2 || args[1].equals("-")) {
            lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))
                    .lines().toList();
        } else {
            lines = Files.readAllLines(Path.of(args[1]), StandardCharsets.UTF_8);
        }
        int errors = 0;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            try {
                IrcMessage.parse(line);
            } catch (IrcMessage.ParseException e) {
                errors++;
                System.out.println("line " + (i + 1) + ": " + e.getMessage());
            }
        }
        System.out.println(errors == 0
                ? "OK: " + lines.size() + " lines checked, no errors"
                : "FAIL: " + errors + " malformed line(s)");
        return errors == 0 ? 0 : 1;
    }

    // -------------------------------------------------------------------- serve

    private static int serveCommand(String[] args) throws IOException {
        int port = 6667;
        for (int i = 1; i < args.length - 1; i++) {
            if (args[i].equals("--port")) {
                port = Integer.parseInt(args[i + 1]);
            }
        }
        IrcServer server = new IrcServer();
        Map<Integer, PrintWriter> writers = new ConcurrentHashMap<>();
        Object lock = new Object();
        try (ServerSocket listener = new ServerSocket(port)) {
            System.out.println("IrcForge listening on port " + port + " (Ctrl-C to stop)");
            while (true) {
                Socket socket = listener.accept();
                Thread thread = new Thread(() -> {
                    int sessionId;
                    synchronized (lock) {
                        sessionId = server.connect();
                    }
                    try (socket;
                         BufferedReader in = new BufferedReader(new InputStreamReader(
                                 socket.getInputStream(), StandardCharsets.UTF_8));
                         PrintWriter out = new PrintWriter(socket.getOutputStream(), true,
                                 StandardCharsets.UTF_8)) {
                        writers.put(sessionId, out);
                        String line;
                        while ((line = in.readLine()) != null) {
                            List<IrcServer.Outbound> replies;
                            synchronized (lock) {
                                replies = server.handle(sessionId, line);
                            }
                            if (deliver(replies, writers)) {
                                break;
                            }
                        }
                    } catch (IOException ignored) {
                        // client vanished; fall through to disconnect broadcast
                    } finally {
                        writers.remove(sessionId);
                        List<IrcServer.Outbound> replies;
                        synchronized (lock) {
                            replies = server.disconnect(sessionId, "Connection closed");
                        }
                        deliver(replies, writers);
                    }
                });
                thread.setDaemon(true);
                thread.start();
            }
        }
    }

    /** Returns true when the caller's own session was closed by the core. */
    private static boolean deliver(List<IrcServer.Outbound> replies, Map<Integer, PrintWriter> writers) {
        boolean closeSelf = false;
        for (IrcServer.Outbound out : replies) {
            PrintWriter writer = writers.get(out.sessionId());
            if (writer != null) {
                writer.print(out.line() + "\r\n");
                writer.flush();
            }
            if (out.closeAfter()) {
                closeSelf = true;
            }
        }
        return closeSelf;
    }

    // ------------------------------------------------------------------ connect

    private static int connectCommand(String[] args) throws IOException {
        if (args.length < 4) {
            System.err.println("connect needs host, port and nick");
            return 2;
        }
        String host = args[1];
        int port = Integer.parseInt(args[2]);
        String nick = args[3];
        IrcClient client = new IrcClient();
        try (Socket socket = new Socket(host, port);
             BufferedReader in = new BufferedReader(new InputStreamReader(
                     socket.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8);
             BufferedReader stdin = new BufferedReader(new InputStreamReader(
                     System.in, StandardCharsets.UTF_8))) {
            for (String line : client.registrationLines(nick, nick, nick)) {
                out.print(line + "\r\n");
            }
            out.flush();
            Thread reader = new Thread(() -> {
                try {
                    String line;
                    while ((line = in.readLine()) != null) {
                        System.out.println(line);
                        for (String reply : client.onLine(line)) {
                            out.print(reply + "\r\n");
                            out.flush();
                        }
                    }
                } catch (IOException ignored) {
                    // socket closed
                }
            });
            reader.setDaemon(true);
            reader.start();
            System.out.println("Connected. Commands: /join #chan, /msg target text, /quit; "
                    + "anything else is sent raw.");
            String currentChannel = null;
            String input;
            while ((input = stdin.readLine()) != null) {
                if (input.startsWith("/join ")) {
                    currentChannel = input.substring(6).trim();
                    out.print(client.join(currentChannel) + "\r\n");
                } else if (input.startsWith("/msg ")) {
                    String[] parts = input.substring(5).split(" ", 2);
                    if (parts.length == 2) {
                        out.print(client.privmsg(parts[0], parts[1]) + "\r\n");
                    }
                } else if (input.equals("/quit")) {
                    out.print(client.quit("bye") + "\r\n");
                    out.flush();
                    break;
                } else if (!input.isEmpty() && !input.startsWith("/") && currentChannel != null) {
                    out.print(client.privmsg(currentChannel, input) + "\r\n");
                } else if (!input.isEmpty()) {
                    out.print(input + "\r\n");
                }
                out.flush();
            }
        }
        return 0;
    }
}
