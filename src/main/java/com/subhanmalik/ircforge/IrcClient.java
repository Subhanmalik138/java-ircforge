package com.subhanmalik.ircforge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Transport-free IRC client core: builds outbound command lines and folds
 * inbound server lines into typed {@link Event}s plus tracked state
 * (registration, joined channels, names, topics). PING is answered with PONG
 * automatically; the caller just ships whatever {@link #onLine} returns.
 */
public final class IrcClient {

    public enum EventType {
        WELCOME, JOIN, PART, QUIT, NICK, PRIVMSG, NOTICE, TOPIC, NAMES,
        MODE, INVITE, KICK, NUMERIC, ERROR, OTHER
    }

    /** source = prefix nick (or server), target = channel/nick, text = trailing. */
    public record Event(EventType type, String source, String target, String text, IrcMessage raw) {
    }

    private String nick;
    private boolean registered;
    private final Set<String> channels = new LinkedHashSet<>(); // display names
    private final Map<String, Map<String, String>> namesByChannel = new LinkedHashMap<>(); // folded -> nick -> prefix
    private final Map<String, String> topics = new LinkedHashMap<>(); // folded -> topic
    private final List<Event> events = new ArrayList<>();

    // ------------------------------------------------------------ outbound

    public List<String> registrationLines(String nick, String user, String realName) {
        if (!IrcMessage.isValidNick(nick)) {
            throw new IllegalArgumentException("invalid nick: " + nick);
        }
        this.nick = nick;
        return List.of(
                IrcMessage.of("NICK", nick).toWire(),
                IrcMessage.ofTrailing("USER", user, "0", "*", realName).toWire());
    }

    public String join(String channel) {
        requireChannel(channel);
        return IrcMessage.of("JOIN", channel).toWire();
    }

    public String join(String channel, String key) {
        requireChannel(channel);
        return IrcMessage.of("JOIN", channel, key).toWire();
    }

    public String part(String channel, String reason) {
        requireChannel(channel);
        return IrcMessage.ofTrailing("PART", channel, reason).toWire();
    }

    public String privmsg(String target, String text) {
        requireText(text);
        return IrcMessage.ofTrailing("PRIVMSG", target, text).toWire();
    }

    public String notice(String target, String text) {
        requireText(text);
        return IrcMessage.ofTrailing("NOTICE", target, text).toWire();
    }

    /** CTCP request, e.g. ctcp("bob", "VERSION", null) or ("#chan", "ACTION", "waves"). */
    public String ctcp(String target, String command, String args) {
        String payload = "\u0001" + command.toUpperCase() + (args == null ? "" : " " + args) + "\u0001";
        return privmsg(target, payload);
    }

    public String topic(String channel, String newTopic) {
        requireChannel(channel);
        return newTopic == null
                ? IrcMessage.of("TOPIC", channel).toWire()
                : IrcMessage.ofTrailing("TOPIC", channel, newTopic).toWire();
    }

    public String names(String channel) {
        requireChannel(channel);
        return IrcMessage.of("NAMES", channel).toWire();
    }

    public String whois(String targetNick) {
        return IrcMessage.of("WHOIS", targetNick).toWire();
    }

    public String quit(String reason) {
        return IrcMessage.ofTrailing("QUIT", reason).toWire();
    }

    private static void requireChannel(String channel) {
        if (!IrcMessage.isValidChannel(channel)) {
            throw new IllegalArgumentException("invalid channel: " + channel);
        }
    }

    private static void requireText(String text) {
        if (text == null || text.isEmpty() || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("message text must be non-empty and single-line");
        }
    }

    // ------------------------------------------------------------- inbound

    /**
     * Folds one server line into state and returns lines to send back
     * (currently only PONG replies). The event is appended to {@link #events()}.
     */
    public List<String> onLine(String line) {
        IrcMessage msg = IrcMessage.parse(line);
        List<String> replies = new ArrayList<>();
        String source = msg.prefixNick();
        switch (msg.command()) {
            case "PING" -> replies.add(IrcMessage.ofTrailing("PONG", msg.param(0, "")).toWire());
            case "001" -> {
                registered = true;
                if (msg.param(0) != null) {
                    nick = msg.param(0);
                }
                add(EventType.WELCOME, source, nick, msg.trailing(), msg);
            }
            case "JOIN" -> {
                String channel = msg.param(0, "");
                if (isSelf(source)) {
                    channels.add(channel);
                }
                add(EventType.JOIN, source, channel, "", msg);
            }
            case "PART" -> {
                String channel = msg.param(0, "");
                if (isSelf(source)) {
                    forgetChannel(channel);
                } else {
                    removeName(channel, source);
                }
                add(EventType.PART, source, channel, msg.param(1, ""), msg);
            }
            case "QUIT" -> {
                for (Map<String, String> names : namesByChannel.values()) {
                    names.keySet().removeIf(n -> IrcMessage.equalsFolded(n, source));
                }
                add(EventType.QUIT, source, null, msg.trailing(), msg);
            }
            case "NICK" -> {
                String newNick = msg.param(0, "");
                if (isSelf(source)) {
                    nick = newNick;
                }
                for (Map<String, String> names : namesByChannel.values()) {
                    String prefix = null;
                    String oldKey = null;
                    for (Map.Entry<String, String> e : names.entrySet()) {
                        if (IrcMessage.equalsFolded(e.getKey(), source)) {
                            oldKey = e.getKey();
                            prefix = e.getValue();
                        }
                    }
                    if (oldKey != null) {
                        names.remove(oldKey);
                        names.put(newNick, prefix);
                    }
                }
                add(EventType.NICK, source, newNick, "", msg);
            }
            case "PRIVMSG" -> add(EventType.PRIVMSG, source, msg.param(0), msg.param(1, ""), msg);
            case "NOTICE" -> add(EventType.NOTICE, source, msg.param(0), msg.param(1, ""), msg);
            case "TOPIC" -> {
                topics.put(IrcMessage.fold(msg.param(0, "")), msg.param(1, ""));
                add(EventType.TOPIC, source, msg.param(0), msg.param(1, ""), msg);
            }
            case "332" -> {
                topics.put(IrcMessage.fold(msg.param(1, "")), msg.param(2, ""));
                add(EventType.TOPIC, source, msg.param(1), msg.param(2, ""), msg);
            }
            case "353" -> {
                String channel = msg.param(2, "");
                Map<String, String> names = namesByChannel.computeIfAbsent(
                        IrcMessage.fold(channel), k -> new LinkedHashMap<>());
                for (String entry : msg.param(3, "").split(" ")) {
                    if (entry.isEmpty()) {
                        continue;
                    }
                    String prefix = "";
                    int i = 0;
                    while (i < entry.length() && "@%+~&".indexOf(entry.charAt(i)) >= 0) {
                        prefix += entry.charAt(i++);
                    }
                    names.put(entry.substring(i), prefix);
                }
                add(EventType.NAMES, source, channel, msg.param(3, ""), msg);
            }
            case "MODE" -> add(EventType.MODE, source, msg.param(0), msg.param(1, ""), msg);
            case "INVITE" -> add(EventType.INVITE, source, msg.param(1), msg.param(0, ""), msg);
            case "KICK" -> {
                String channel = msg.param(0, "");
                String victim = msg.param(1, "");
                if (isSelf(victim)) {
                    forgetChannel(channel);
                } else {
                    removeName(channel, victim);
                }
                add(EventType.KICK, source, channel, victim + ": " + msg.param(2, ""), msg);
            }
            case "ERROR" -> add(EventType.ERROR, source, null, msg.trailing(), msg);
            default -> add(msg.isNumeric() ? EventType.NUMERIC : EventType.OTHER,
                    source, msg.param(0), msg.trailing(), msg);
        }
        return replies;
    }

    private void add(EventType type, String source, String target, String text, IrcMessage raw) {
        events.add(new Event(type, source, target, text, raw));
    }

    private boolean isSelf(String other) {
        return nick != null && other != null && IrcMessage.equalsFolded(nick, other);
    }

    private void forgetChannel(String channel) {
        channels.removeIf(c -> IrcMessage.equalsFolded(c, channel));
        namesByChannel.remove(IrcMessage.fold(channel));
        topics.remove(IrcMessage.fold(channel));
    }

    private void removeName(String channel, String who) {
        Map<String, String> names = namesByChannel.get(IrcMessage.fold(channel));
        if (names != null && who != null) {
            names.keySet().removeIf(n -> IrcMessage.equalsFolded(n, who));
        }
    }

    // ---------------------------------------------------------------- state

    public String nick() {
        return nick;
    }

    public boolean isRegistered() {
        return registered;
    }

    public Set<String> channels() {
        return Set.copyOf(channels);
    }

    /** Nick -> mode prefix ("@", "+", or "") for a channel, empty if unknown. */
    public Map<String, String> channelNames(String channel) {
        Map<String, String> names = namesByChannel.get(IrcMessage.fold(channel));
        return names == null ? Map.of() : Map.copyOf(names);
    }

    public String topic(String channel) {
        return topics.get(IrcMessage.fold(channel));
    }

    public List<Event> events() {
        return List.copyOf(events);
    }
}
