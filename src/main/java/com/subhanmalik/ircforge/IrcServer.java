package com.subhanmalik.ircforge;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Transport-free IRC server core (RFC 2812 subset).
 *
 * <p>The core owns sessions and channels and turns one inbound line into a
 * list of {@link Outbound} lines; sockets live in {@code Main}. That split
 * keeps every protocol rule — registration, channel modes, error numerics —
 * unit-testable without a network, and the demo runs two clients against the
 * same core in memory.
 *
 * <p>Implemented: NICK/USER registration with the 001-004 welcome burst and
 * MOTD, JOIN/PART/TOPIC/NAMES/LIST, PRIVMSG/NOTICE to channels and users,
 * channel modes {@code i m t n k l o v}, INVITE, KICK, WHOIS, AWAY,
 * PING/PONG, VERSION, MOTD, QUIT. Nick/channel identity uses RFC 1459
 * casemapping throughout.
 */
public final class IrcServer {

    /** One line to deliver; {@code closeAfter} ends the session once sent. */
    public record Outbound(int sessionId, String line, boolean closeAfter) {
        public Outbound(int sessionId, String line) {
            this(sessionId, line, false);
        }
    }

    private enum MemberMode { OP, VOICE }

    private static final class Session {
        final int id;
        String nick;
        String user;
        String realName;
        String away;
        boolean registered;
        boolean closed;
        final Set<String> channels = new LinkedHashSet<>(); // folded names

        Session(int id) {
            this.id = id;
        }

        String hostmask() {
            return nick + "!" + user + "@localhost";
        }
    }

    private static final class Channel {
        final String name; // as first created, for display
        String topic;
        final Map<Integer, EnumSet<MemberMode>> members = new LinkedHashMap<>();
        boolean inviteOnly;
        boolean moderated;
        boolean topicLock = true;
        boolean noOutside = true;
        String key;
        int limit; // 0 = unlimited
        final Set<String> invites = new LinkedHashSet<>(); // folded nicks

        Channel(String name) {
            this.name = name;
        }
    }

    private final String serverName;
    private final String version;
    private final String created;
    private final List<String> motd;
    private final Map<Integer, Session> sessions = new LinkedHashMap<>();
    private final Map<String, Channel> channels = new LinkedHashMap<>(); // folded name -> channel
    private int nextSessionId = 1;

    public IrcServer() {
        this("ircforge.local", "IrcForge-1.0", "2026-12-23",
                List.of("Welcome to IrcForge.", "Be kind; the ops are watching."));
    }

    public IrcServer(String serverName, String version, String created, List<String> motd) {
        this.serverName = serverName;
        this.version = version;
        this.created = created;
        this.motd = List.copyOf(motd);
    }

    public int connect() {
        int id = nextSessionId++;
        sessions.put(id, new Session(id));
        return id;
    }

    public int sessionCount() {
        return sessions.size();
    }

    public int channelCount() {
        return channels.size();
    }

    public boolean isRegistered(int sessionId) {
        Session s = sessions.get(sessionId);
        return s != null && s.registered;
    }

    /** Abrupt disconnect (socket dropped): same QUIT broadcast as a clean QUIT. */
    public List<Outbound> disconnect(int sessionId, String reason) {
        Session s = sessions.get(sessionId);
        if (s == null || s.closed) {
            return List.of();
        }
        List<Outbound> out = new ArrayList<>();
        quit(s, reason, out, false);
        return out;
    }

    public List<Outbound> handle(int sessionId, String line) {
        Session s = sessions.get(sessionId);
        List<Outbound> out = new ArrayList<>();
        if (s == null || s.closed) {
            return out;
        }
        IrcMessage msg;
        try {
            msg = IrcMessage.parse(line);
        } catch (IrcMessage.ParseException e) {
            numeric(s, out, "400", "*", "Malformed message: " + e.getMessage());
            return out;
        }
        switch (msg.command()) {
            case "CAP" -> handleCap(s, msg, out);
            case "NICK" -> handleNick(s, msg, out);
            case "USER" -> handleUser(s, msg, out);
            case "PING" -> send(s, out, IrcMessage.ofTrailing("PONG", serverName, msg.param(0, "")));
            case "PONG" -> { /* keepalive reply; nothing to do */ }
            case "QUIT" -> quit(s, msg.param(0, "Client Quit"), out, true);
            default -> {
                if (!s.registered) {
                    numeric(s, out, "451", "*", "You have not registered");
                    return out;
                }
                switch (msg.command()) {
                    case "JOIN" -> handleJoin(s, msg, out);
                    case "PART" -> handlePart(s, msg, out);
                    case "TOPIC" -> handleTopic(s, msg, out);
                    case "NAMES" -> handleNames(s, msg, out);
                    case "LIST" -> handleList(s, out);
                    case "PRIVMSG" -> handleMessage(s, msg, out, false);
                    case "NOTICE" -> handleMessage(s, msg, out, true);
                    case "MODE" -> handleMode(s, msg, out);
                    case "INVITE" -> handleInvite(s, msg, out);
                    case "KICK" -> handleKick(s, msg, out);
                    case "WHOIS" -> handleWhois(s, msg, out);
                    case "AWAY" -> handleAway(s, msg, out);
                    case "MOTD" -> sendMotd(s, out);
                    case "VERSION" -> numeric(s, out, "351", version + "." + serverName, "IrcForge");
                    default -> numeric(s, out, "421", msg.command(), "Unknown command");
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------- registration

    private void handleCap(Session s, IrcMessage msg, List<Outbound> out) {
        String sub = msg.param(0, "").toUpperCase();
        if (sub.equals("LS")) {
            send(s, out, IrcMessage.of("CAP", "*", "LS", "multi-prefix server-time"));
        } else if (sub.equals("REQ")) {
            send(s, out, IrcMessage.of("CAP", "*", "ACK", msg.param(1, "")));
        } else if (sub.equals("END")) {
            maybeRegister(s, out);
        } else {
            numeric(s, out, "410", sub, "Invalid CAP command");
        }
    }

    private void handleNick(Session s, IrcMessage msg, List<Outbound> out) {
        String nick = msg.param(0);
        if (nick == null || nick.isEmpty()) {
            numeric(s, out, "431", "No nickname given");
            return;
        }
        if (!IrcMessage.isValidNick(nick)) {
            numeric(s, out, "432", nick, "Erroneous nickname");
            return;
        }
        Session clash = findByNick(nick);
        if (clash != null && clash != s) {
            numeric(s, out, "433", nick, "Nickname is already in use");
            return;
        }
        String oldMask = s.registered ? s.hostmask() : null;
        s.nick = nick;
        if (oldMask != null) {
            IrcMessage change = IrcMessage.of("NICK", nick).withPrefix(oldMask);
            Set<Integer> audience = new LinkedHashSet<>();
            audience.add(s.id);
            for (String folded : s.channels) {
                Channel ch = channels.get(folded);
                if (ch != null) {
                    audience.addAll(ch.members.keySet());
                }
            }
            for (int id : audience) {
                out.add(new Outbound(id, change.toWire()));
            }
        } else {
            maybeRegister(s, out);
        }
    }

    private void handleUser(Session s, IrcMessage msg, List<Outbound> out) {
        if (s.registered) {
            numeric(s, out, "462", "You may not reregister");
            return;
        }
        if (msg.params().size() < 4) {
            numeric(s, out, "461", "USER", "Not enough parameters");
            return;
        }
        s.user = msg.param(0);
        s.realName = msg.param(3);
        maybeRegister(s, out);
    }

    private void maybeRegister(Session s, List<Outbound> out) {
        if (s.registered || s.nick == null || s.user == null) {
            return;
        }
        s.registered = true;
        numeric(s, out, "001", "Welcome to the Internet Relay Network " + s.hostmask());
        numeric(s, out, "002", "Your host is " + serverName + ", running version " + version);
        numeric(s, out, "003", "This server was created " + created);
        numeric(s, out, "004", serverName, version, "o", "imntklov");
        sendMotd(s, out);
    }

    private void sendMotd(Session s, List<Outbound> out) {
        if (motd.isEmpty()) {
            numeric(s, out, "422", "MOTD File is missing");
            return;
        }
        numeric(s, out, "375", "- " + serverName + " Message of the day -");
        for (String line : motd) {
            numeric(s, out, "372", "- " + line);
        }
        numeric(s, out, "376", "End of /MOTD command");
    }

    private void quit(Session s, String reason, List<Outbound> out, boolean sendError) {
        if (s.closed) {
            return;
        }
        s.closed = true;
        if (s.registered) {
            IrcMessage quit = IrcMessage.ofTrailing("QUIT", reason).withPrefix(s.hostmask());
            Set<Integer> audience = new LinkedHashSet<>();
            for (String folded : s.channels) {
                Channel ch = channels.get(folded);
                if (ch != null) {
                    audience.addAll(ch.members.keySet());
                }
            }
            audience.remove(s.id);
            for (int id : audience) {
                out.add(new Outbound(id, quit.toWire()));
            }
        }
        for (String folded : s.channels) {
            Channel ch = channels.get(folded);
            if (ch != null) {
                ch.members.remove(s.id);
                if (ch.members.isEmpty()) {
                    channels.remove(folded);
                }
            }
        }
        s.channels.clear();
        sessions.remove(s.id);
        if (sendError) {
            out.add(new Outbound(s.id, "ERROR :Closing Link: " + reason, true));
        }
    }

    // ---------------------------------------------------------------- channels

    private void handleJoin(Session s, IrcMessage msg, List<Outbound> out) {
        String list = msg.param(0);
        if (list == null) {
            numeric(s, out, "461", "JOIN", "Not enough parameters");
            return;
        }
        if (list.equals("0")) { // JOIN 0 parts every channel
            for (String folded : List.copyOf(s.channels)) {
                partChannel(s, channels.get(folded), "Leaving", out);
            }
            return;
        }
        String[] names = list.split(",", -1);
        String[] keys = msg.param(1, "").split(",", -1);
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            String key = i < keys.length ? keys[i] : null;
            if (!IrcMessage.isValidChannel(name)) {
                numeric(s, out, "403", name, "No such channel");
                continue;
            }
            String folded = IrcMessage.fold(name);
            Channel ch = channels.get(folded);
            boolean fresh = ch == null;
            if (fresh) {
                ch = new Channel(name);
            }
            if (ch.members.containsKey(s.id)) {
                continue;
            }
            if (ch.inviteOnly && !ch.invites.contains(IrcMessage.fold(s.nick))) {
                numeric(s, out, "473", ch.name, "Cannot join channel (+i)");
                continue;
            }
            if (ch.key != null && !ch.key.equals(key)) {
                numeric(s, out, "475", ch.name, "Cannot join channel (+k)");
                continue;
            }
            if (ch.limit > 0 && ch.members.size() >= ch.limit) {
                numeric(s, out, "471", ch.name, "Cannot join channel (+l)");
                continue;
            }
            if (fresh) {
                channels.put(folded, ch);
            }
            EnumSet<MemberMode> modes = EnumSet.noneOf(MemberMode.class);
            if (fresh) {
                modes.add(MemberMode.OP); // channel creator is op
            }
            ch.members.put(s.id, modes);
            ch.invites.remove(IrcMessage.fold(s.nick));
            s.channels.add(folded);
            broadcast(ch, IrcMessage.of("JOIN", ch.name).withPrefix(s.hostmask()), out);
            if (ch.topic != null) {
                numeric(s, out, "332", ch.name, ch.topic);
            } else {
                numeric(s, out, "331", ch.name, "No topic is set");
            }
            sendNames(s, ch, out);
        }
    }

    private void handlePart(Session s, IrcMessage msg, List<Outbound> out) {
        String list = msg.param(0);
        if (list == null) {
            numeric(s, out, "461", "PART", "Not enough parameters");
            return;
        }
        String reason = msg.param(1, s.nick);
        for (String name : list.split(",", -1)) {
            Channel ch = channels.get(IrcMessage.fold(name));
            if (ch == null) {
                numeric(s, out, "403", name, "No such channel");
            } else if (!ch.members.containsKey(s.id)) {
                numeric(s, out, "442", ch.name, "You're not on that channel");
            } else {
                partChannel(s, ch, reason, out);
            }
        }
    }

    private void partChannel(Session s, Channel ch, String reason, List<Outbound> out) {
        if (ch == null) {
            return;
        }
        broadcast(ch, IrcMessage.ofTrailing("PART", ch.name, reason).withPrefix(s.hostmask()), out);
        ch.members.remove(s.id);
        s.channels.remove(IrcMessage.fold(ch.name));
        if (ch.members.isEmpty()) {
            channels.remove(IrcMessage.fold(ch.name));
        }
    }

    private void handleTopic(Session s, IrcMessage msg, List<Outbound> out) {
        String name = msg.param(0);
        if (name == null) {
            numeric(s, out, "461", "TOPIC", "Not enough parameters");
            return;
        }
        Channel ch = channels.get(IrcMessage.fold(name));
        if (ch == null) {
            numeric(s, out, "403", name, "No such channel");
            return;
        }
        if (msg.params().size() < 2) {
            if (ch.topic != null) {
                numeric(s, out, "332", ch.name, ch.topic);
            } else {
                numeric(s, out, "331", ch.name, "No topic is set");
            }
            return;
        }
        if (!ch.members.containsKey(s.id)) {
            numeric(s, out, "442", ch.name, "You're not on that channel");
            return;
        }
        if (ch.topicLock && !isOp(ch, s.id)) {
            numeric(s, out, "482", ch.name, "You're not channel operator");
            return;
        }
        ch.topic = msg.param(1).isEmpty() ? null : msg.param(1);
        broadcast(ch, IrcMessage.ofTrailing("TOPIC", ch.name, msg.param(1)).withPrefix(s.hostmask()), out);
    }

    private void handleNames(Session s, IrcMessage msg, List<Outbound> out) {
        String name = msg.param(0);
        if (name == null) {
            for (Channel ch : channels.values()) {
                sendNames(s, ch, out);
            }
            return;
        }
        Channel ch = channels.get(IrcMessage.fold(name));
        if (ch != null) {
            sendNames(s, ch, out);
        } else {
            numeric(s, out, "366", name, "End of /NAMES list");
        }
    }

    private void sendNames(Session s, Channel ch, List<Outbound> out) {
        StringBuilder names = new StringBuilder();
        for (Map.Entry<Integer, EnumSet<MemberMode>> e : ch.members.entrySet()) {
            Session member = sessions.get(e.getKey());
            if (member == null) {
                continue;
            }
            if (names.length() > 0) {
                names.append(' ');
            }
            if (e.getValue().contains(MemberMode.OP)) {
                names.append('@');
            } else if (e.getValue().contains(MemberMode.VOICE)) {
                names.append('+');
            }
            names.append(member.nick);
        }
        numeric(s, out, "353", "=", ch.name, names.toString());
        numeric(s, out, "366", ch.name, "End of /NAMES list");
    }

    private void handleList(Session s, List<Outbound> out) {
        numeric(s, out, "321", "Channel", "Users  Name");
        for (Channel ch : channels.values()) {
            numeric(s, out, "322", ch.name, String.valueOf(ch.members.size()),
                    ch.topic == null ? "" : ch.topic);
        }
        numeric(s, out, "323", "End of /LIST");
    }

    // ---------------------------------------------------------------- messages

    private void handleMessage(Session s, IrcMessage msg, List<Outbound> out, boolean notice) {
        String target = msg.param(0);
        String text = msg.param(1);
        if (target == null) {
            if (!notice) {
                numeric(s, out, "411", "No recipient given (" + msg.command() + ")");
            }
            return;
        }
        if (text == null || text.isEmpty()) {
            if (!notice) {
                numeric(s, out, "412", "No text to send");
            }
            return;
        }
        IrcMessage relay = IrcMessage.ofTrailing(msg.command(), target, text).withPrefix(s.hostmask());
        if (IrcMessage.isChannelName(target)) {
            Channel ch = channels.get(IrcMessage.fold(target));
            if (ch == null) {
                if (!notice) {
                    numeric(s, out, "403", target, "No such channel");
                }
                return;
            }
            boolean member = ch.members.containsKey(s.id);
            if (ch.noOutside && !member) {
                if (!notice) {
                    numeric(s, out, "404", ch.name, "Cannot send to channel");
                }
                return;
            }
            if (ch.moderated && member
                    && !ch.members.get(s.id).contains(MemberMode.OP)
                    && !ch.members.get(s.id).contains(MemberMode.VOICE)) {
                if (!notice) {
                    numeric(s, out, "404", ch.name, "Cannot send to channel");
                }
                return;
            }
            for (int id : ch.members.keySet()) {
                if (id != s.id) {
                    out.add(new Outbound(id, relay.toWire()));
                }
            }
        } else {
            Session dest = findByNick(target);
            if (dest == null || !dest.registered) {
                if (!notice) {
                    numeric(s, out, "401", target, "No such nick/channel");
                }
                return;
            }
            out.add(new Outbound(dest.id, relay.toWire()));
            if (!notice && dest.away != null) {
                numeric(s, out, "301", dest.nick, dest.away);
            }
        }
    }

    // ------------------------------------------------------------------- modes

    private void handleMode(Session s, IrcMessage msg, List<Outbound> out) {
        String name = msg.param(0);
        if (name == null) {
            numeric(s, out, "461", "MODE", "Not enough parameters");
            return;
        }
        if (!IrcMessage.isChannelName(name)) {
            numeric(s, out, "502", "Can't change mode for other users");
            return;
        }
        Channel ch = channels.get(IrcMessage.fold(name));
        if (ch == null) {
            numeric(s, out, "403", name, "No such channel");
            return;
        }
        String modestring = msg.param(1);
        if (modestring == null) {
            StringBuilder modes = new StringBuilder("+");
            List<String> args = new ArrayList<>();
            if (ch.inviteOnly) modes.append('i');
            if (ch.moderated) modes.append('m');
            if (ch.noOutside) modes.append('n');
            if (ch.topicLock) modes.append('t');
            if (ch.key != null) {
                modes.append('k');
                args.add(ch.members.containsKey(s.id) ? ch.key : "*");
            }
            if (ch.limit > 0) {
                modes.append('l');
                args.add(String.valueOf(ch.limit));
            }
            List<String> params = new ArrayList<>(List.of(ch.name, modes.toString()));
            params.addAll(args);
            numeric(s, out, "324", params.toArray(new String[0]));
            return;
        }
        if (!isOp(ch, s.id)) {
            numeric(s, out, "482", ch.name, "You're not channel operator");
            return;
        }
        boolean adding = true;
        int argIndex = 2;
        StringBuilder applied = new StringBuilder();
        List<String> appliedArgs = new ArrayList<>();
        char sign = 0;
        for (char c : modestring.toCharArray()) {
            if (c == '+' || c == '-') {
                adding = c == '+';
                continue;
            }
            switch (c) {
                case 'i' -> ch.inviteOnly = adding;
                case 'm' -> ch.moderated = adding;
                case 'n' -> ch.noOutside = adding;
                case 't' -> ch.topicLock = adding;
                case 'k' -> {
                    if (adding) {
                        String key = msg.param(argIndex++);
                        if (key == null) {
                            numeric(s, out, "461", "MODE", "Not enough parameters");
                            continue;
                        }
                        ch.key = key;
                        appliedArgs.add(key);
                    } else {
                        ch.key = null;
                        appliedArgs.add("*");
                    }
                }
                case 'l' -> {
                    if (adding) {
                        String value = msg.param(argIndex++);
                        int limit;
                        try {
                            limit = Integer.parseInt(value);
                            if (limit <= 0) {
                                throw new NumberFormatException();
                            }
                        } catch (RuntimeException e) {
                            numeric(s, out, "461", "MODE", "Invalid limit");
                            continue;
                        }
                        ch.limit = limit;
                        appliedArgs.add(value);
                    } else {
                        ch.limit = 0;
                    }
                }
                case 'o', 'v' -> {
                    String nick = msg.param(argIndex++);
                    Session target = nick == null ? null : findByNick(nick);
                    if (target == null || !ch.members.containsKey(target.id)) {
                        numeric(s, out, "441", String.valueOf(nick), ch.name,
                                "They aren't on that channel");
                        continue;
                    }
                    MemberMode mode = c == 'o' ? MemberMode.OP : MemberMode.VOICE;
                    if (adding) {
                        ch.members.get(target.id).add(mode);
                    } else {
                        ch.members.get(target.id).remove(mode);
                    }
                    appliedArgs.add(target.nick);
                }
                default -> {
                    numeric(s, out, "472", String.valueOf(c), "is unknown mode char to me");
                    continue;
                }
            }
            char newSign = adding ? '+' : '-';
            if (newSign != sign) {
                applied.append(newSign);
                sign = newSign;
            }
            applied.append(c);
        }
        if (applied.length() > 0) {
            List<String> params = new ArrayList<>(List.of(ch.name, applied.toString()));
            params.addAll(appliedArgs);
            broadcast(ch, IrcMessage.of("MODE", params.toArray(new String[0]))
                    .withPrefix(s.hostmask()), out);
        }
    }

    private void handleInvite(Session s, IrcMessage msg, List<Outbound> out) {
        String nick = msg.param(0);
        String name = msg.param(1);
        if (nick == null || name == null) {
            numeric(s, out, "461", "INVITE", "Not enough parameters");
            return;
        }
        Session target = findByNick(nick);
        if (target == null || !target.registered) {
            numeric(s, out, "401", nick, "No such nick/channel");
            return;
        }
        Channel ch = channels.get(IrcMessage.fold(name));
        if (ch == null) {
            numeric(s, out, "403", name, "No such channel");
            return;
        }
        if (!ch.members.containsKey(s.id)) {
            numeric(s, out, "442", ch.name, "You're not on that channel");
            return;
        }
        if (ch.members.containsKey(target.id)) {
            numeric(s, out, "443", target.nick, ch.name, "is already on channel");
            return;
        }
        if (ch.inviteOnly && !isOp(ch, s.id)) {
            numeric(s, out, "482", ch.name, "You're not channel operator");
            return;
        }
        ch.invites.add(IrcMessage.fold(target.nick));
        numeric(s, out, "341", target.nick, ch.name);
        out.add(new Outbound(target.id,
                IrcMessage.of("INVITE", target.nick, ch.name).withPrefix(s.hostmask()).toWire()));
        if (target.away != null) {
            numeric(s, out, "301", target.nick, target.away);
        }
    }

    private void handleKick(Session s, IrcMessage msg, List<Outbound> out) {
        String name = msg.param(0);
        String nick = msg.param(1);
        if (name == null || nick == null) {
            numeric(s, out, "461", "KICK", "Not enough parameters");
            return;
        }
        Channel ch = channels.get(IrcMessage.fold(name));
        if (ch == null) {
            numeric(s, out, "403", name, "No such channel");
            return;
        }
        if (!ch.members.containsKey(s.id)) {
            numeric(s, out, "442", ch.name, "You're not on that channel");
            return;
        }
        if (!isOp(ch, s.id)) {
            numeric(s, out, "482", ch.name, "You're not channel operator");
            return;
        }
        Session target = findByNick(nick);
        if (target == null || !ch.members.containsKey(target.id)) {
            numeric(s, out, "441", nick, ch.name, "They aren't on that channel");
            return;
        }
        String reason = msg.param(2, target.nick);
        broadcast(ch, IrcMessage.ofTrailing("KICK", ch.name, target.nick, reason)
                .withPrefix(s.hostmask()), out);
        ch.members.remove(target.id);
        target.channels.remove(IrcMessage.fold(ch.name));
        if (ch.members.isEmpty()) {
            channels.remove(IrcMessage.fold(ch.name));
        }
    }

    // ------------------------------------------------------------------- misc

    private void handleWhois(Session s, IrcMessage msg, List<Outbound> out) {
        String nick = msg.param(msg.params().size() >= 2 ? 1 : 0);
        if (nick == null) {
            numeric(s, out, "431", "No nickname given");
            return;
        }
        Session target = findByNick(nick);
        if (target == null || !target.registered) {
            numeric(s, out, "401", nick, "No such nick/channel");
            numeric(s, out, "318", nick, "End of /WHOIS list");
            return;
        }
        numeric(s, out, "311", target.nick, target.user, "localhost", "*", target.realName);
        numeric(s, out, "312", target.nick, serverName, version);
        if (!target.channels.isEmpty()) {
            StringBuilder list = new StringBuilder();
            for (String folded : target.channels) {
                Channel ch = channels.get(folded);
                if (ch == null) {
                    continue;
                }
                if (list.length() > 0) {
                    list.append(' ');
                }
                EnumSet<MemberMode> modes = ch.members.get(target.id);
                if (modes != null && modes.contains(MemberMode.OP)) {
                    list.append('@');
                } else if (modes != null && modes.contains(MemberMode.VOICE)) {
                    list.append('+');
                }
                list.append(ch.name);
            }
            numeric(s, out, "319", target.nick, list.toString());
        }
        if (target.away != null) {
            numeric(s, out, "301", target.nick, target.away);
        }
        numeric(s, out, "318", target.nick, "End of /WHOIS list");
    }

    private void handleAway(Session s, IrcMessage msg, List<Outbound> out) {
        String message = msg.param(0);
        if (message == null || message.isEmpty()) {
            s.away = null;
            numeric(s, out, "305", "You are no longer marked as being away");
        } else {
            s.away = message;
            numeric(s, out, "306", "You have been marked as being away");
        }
    }

    // ----------------------------------------------------------------- helpers

    private Session findByNick(String nick) {
        String folded = IrcMessage.fold(nick);
        for (Session s : sessions.values()) {
            if (s.nick != null && IrcMessage.fold(s.nick).equals(folded)) {
                return s;
            }
        }
        return null;
    }

    private boolean isOp(Channel ch, int sessionId) {
        EnumSet<MemberMode> modes = ch.members.get(sessionId);
        return modes != null && modes.contains(MemberMode.OP);
    }

    private void broadcast(Channel ch, IrcMessage msg, List<Outbound> out) {
        for (int id : ch.members.keySet()) {
            out.add(new Outbound(id, msg.toWire()));
        }
    }

    private void send(Session s, List<Outbound> out, IrcMessage msg) {
        out.add(new Outbound(s.id, msg.withPrefix(serverName).toWire()));
    }

    private void numeric(Session s, List<Outbound> out, String code, String... params) {
        List<String> all = new ArrayList<>();
        all.add(s.nick == null ? "*" : s.nick);
        all.addAll(List.of(params));
        // Most numerics end in a free-text trailing parameter; a few end in
        // structured fields that must not be colon-prefixed.
        boolean trailing = !code.equals("004") && !code.equals("324") && !code.equals("341");
        send(s, out, trailing
                ? IrcMessage.ofTrailing(code, all.toArray(new String[0]))
                : IrcMessage.of(code, all.toArray(new String[0])));
    }
}
