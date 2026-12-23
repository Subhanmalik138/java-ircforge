package com.subhanmalik.ircforge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One IRC protocol message (RFC 2812 section 2.3) with IRCv3 message tags.
 *
 * <p>Wire shape: {@code [@tags] [:prefix] COMMAND [middle ...] [:trailing]}.
 * Parsing is strict about the things real servers reject or misparse:
 * control characters, over-long lines, more than 15 parameters, malformed
 * commands, and tag keys outside the IRCv3 grammar. Tag values are stored
 * unescaped; {@link #toWire()} re-escapes them.
 */
public final class IrcMessage {

    /** RFC 2812: a message is at most 512 bytes including the CRLF. */
    public static final int MAX_LINE_LENGTH = 510;
    /** IRCv3: the tag block may add up to 8191 bytes on top of that. */
    public static final int MAX_TAG_LENGTH = 8191;
    public static final int MAX_PARAMS = 15;

    private final Map<String, String> tags;
    private final String prefix;
    private final String command;
    private final List<String> params;
    /** Whether the final parameter is a trailing (colon) parameter on the wire. */
    private final boolean trailing;

    private IrcMessage(Map<String, String> tags, String prefix, String command,
                       List<String> params, boolean trailing) {
        this.tags = Collections.unmodifiableMap(new LinkedHashMap<>(tags));
        this.prefix = prefix;
        this.command = command;
        this.params = Collections.unmodifiableList(new ArrayList<>(params));
        this.trailing = trailing;
    }

    public static final class ParseException extends IllegalArgumentException {
        public ParseException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------------ parse

    public static IrcMessage parse(String raw) {
        if (raw == null) {
            throw new ParseException("message is null");
        }
        String line = raw;
        if (line.endsWith("\r\n")) {
            line = line.substring(0, line.length() - 2);
        } else if (line.endsWith("\n") || line.endsWith("\r")) {
            line = line.substring(0, line.length() - 1);
        }
        if (line.isEmpty()) {
            throw new ParseException("message is empty");
        }
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n') {
                throw new ParseException("control character at index " + i);
            }
        }

        int pos = 0;
        Map<String, String> tags = new LinkedHashMap<>();
        if (line.charAt(0) == '@') {
            int space = line.indexOf(' ');
            if (space < 0) {
                throw new ParseException("tags present but no command follows");
            }
            if (space - 1 > MAX_TAG_LENGTH) {
                throw new ParseException("tag block exceeds " + MAX_TAG_LENGTH + " bytes");
            }
            parseTags(line.substring(1, space), tags);
            pos = skipSpaces(line, space);
            if (pos >= line.length()) {
                throw new ParseException("tags present but no command follows");
            }
        }
        if (line.length() - pos > MAX_LINE_LENGTH) {
            throw new ParseException("message exceeds " + MAX_LINE_LENGTH + " bytes (excluding tags/CRLF)");
        }

        String prefix = null;
        if (line.charAt(pos) == ':') {
            int space = line.indexOf(' ', pos);
            if (space < 0) {
                throw new ParseException("prefix present but no command follows");
            }
            prefix = line.substring(pos + 1, space);
            if (prefix.isEmpty()) {
                throw new ParseException("empty prefix");
            }
            pos = skipSpaces(line, space);
            if (pos >= line.length()) {
                throw new ParseException("prefix present but no command follows");
            }
        }

        int cmdEnd = line.indexOf(' ', pos);
        String command = (cmdEnd < 0 ? line.substring(pos) : line.substring(pos, cmdEnd)).toUpperCase();
        if (!isValidCommand(command)) {
            throw new ParseException("invalid command: " + command);
        }
        pos = cmdEnd < 0 ? line.length() : skipSpaces(line, cmdEnd);

        List<String> params = new ArrayList<>();
        boolean trailing = false;
        while (pos < line.length()) {
            if (params.size() == MAX_PARAMS) {
                throw new ParseException("more than " + MAX_PARAMS + " parameters");
            }
            if (line.charAt(pos) == ':') {
                trailing = true;
                params.add(line.substring(pos + 1));
                pos = line.length();
            } else {
                int space = line.indexOf(' ', pos);
                String param = space < 0 ? line.substring(pos) : line.substring(pos, space);
                if (param.isEmpty()) {
                    throw new ParseException("empty parameter");
                }
                params.add(param);
                pos = space < 0 ? line.length() : skipSpaces(line, space);
            }
        }
        return new IrcMessage(tags, prefix, command, params, trailing);
    }

    private static void parseTags(String block, Map<String, String> out) {
        if (block.isEmpty()) {
            throw new ParseException("empty tag block");
        }
        for (String part : block.split(";", -1)) {
            if (part.isEmpty()) {
                throw new ParseException("empty tag in tag block");
            }
            int eq = part.indexOf('=');
            String key = eq < 0 ? part : part.substring(0, eq);
            String value = eq < 0 ? null : unescapeTagValue(part.substring(eq + 1));
            if (!isValidTagKey(key)) {
                throw new ParseException("invalid tag key: " + key);
            }
            out.put(key, value);
        }
    }

    private static boolean isValidTagKey(String key) {
        // IRCv3: [ '+' ] [ vendor '/' ] name ; name/vendor are alphanumerics and '-',
        // vendor may also contain '.'.
        String k = key.startsWith("+") ? key.substring(1) : key;
        if (k.isEmpty()) {
            return false;
        }
        int slash = k.indexOf('/');
        String vendor = slash < 0 ? null : k.substring(0, slash);
        String name = slash < 0 ? k : k.substring(slash + 1);
        if (name.isEmpty() || name.indexOf('/') >= 0) {
            return false;
        }
        for (char c : name.toCharArray()) {
            if (!isAsciiAlnum(c) && c != '-') {
                return false;
            }
        }
        if (vendor != null) {
            if (vendor.isEmpty()) {
                return false;
            }
            for (char c : vendor.toCharArray()) {
                if (!isAsciiAlnum(c) && c != '-' && c != '.') {
                    return false;
                }
            }
        }
        return true;
    }

    static String unescapeTagValue(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char next = value.charAt(++i);
                switch (next) {
                    case ':' -> sb.append(';');
                    case 's' -> sb.append(' ');
                    case '\\' -> sb.append('\\');
                    case 'r' -> sb.append('\r');
                    case 'n' -> sb.append('\n');
                    default -> sb.append(next); // spec: unknown escapes drop the backslash
                }
            } else if (c != '\\') {
                sb.append(c);
            }
            // a lone trailing backslash is dropped, per spec
        }
        return sb.toString();
    }

    static String escapeTagValue(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (char c : value.toCharArray()) {
            switch (c) {
                case ';' -> sb.append("\\:");
                case ' ' -> sb.append("\\s");
                case '\\' -> sb.append("\\\\");
                case '\r' -> sb.append("\\r");
                case '\n' -> sb.append("\\n");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isValidCommand(String command) {
        if (command.isEmpty()) {
            return false;
        }
        if (command.length() == 3 && command.chars().allMatch(Character::isDigit)) {
            return true; // numeric reply
        }
        return command.chars().allMatch(c -> c >= 'A' && c <= 'Z');
    }

    private static int skipSpaces(String line, int pos) {
        while (pos < line.length() && line.charAt(pos) == ' ') {
            pos++;
        }
        return pos;
    }

    private static boolean isAsciiAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    // ------------------------------------------------------------------ build

    public static IrcMessage of(String command, String... params) {
        return new IrcMessage(Map.of(), null, checkedCommand(command), List.of(params), false);
    }

    /** Like {@link #of} but forces the final parameter into trailing (colon) form. */
    public static IrcMessage ofTrailing(String command, String... params) {
        return new IrcMessage(Map.of(), null, checkedCommand(command), List.of(params), true);
    }

    public IrcMessage withPrefix(String newPrefix) {
        return new IrcMessage(tags, newPrefix, command, params, trailing);
    }

    public IrcMessage withTag(String key, String value) {
        if (!isValidTagKey(key)) {
            throw new ParseException("invalid tag key: " + key);
        }
        Map<String, String> copy = new LinkedHashMap<>(tags);
        copy.put(key, value);
        return new IrcMessage(copy, prefix, command, params, trailing);
    }

    private static String checkedCommand(String command) {
        String upper = command.toUpperCase();
        if (!isValidCommand(upper)) {
            throw new ParseException("invalid command: " + command);
        }
        return upper;
    }

    public String toWire() {
        StringBuilder sb = new StringBuilder();
        if (!tags.isEmpty()) {
            sb.append('@');
            boolean first = true;
            for (Map.Entry<String, String> e : tags.entrySet()) {
                if (!first) {
                    sb.append(';');
                }
                first = false;
                sb.append(e.getKey());
                if (e.getValue() != null) {
                    sb.append('=').append(escapeTagValue(e.getValue()));
                }
            }
            sb.append(' ');
        }
        if (prefix != null) {
            sb.append(':').append(prefix).append(' ');
        }
        sb.append(command);
        for (int i = 0; i < params.size(); i++) {
            String param = params.get(i);
            boolean last = i == params.size() - 1;
            sb.append(' ');
            if (last && (trailing || param.isEmpty() || param.indexOf(' ') >= 0 || param.startsWith(":"))) {
                sb.append(':');
            }
            sb.append(param);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ access

    public Map<String, String> tags() {
        return tags;
    }

    public String prefix() {
        return prefix;
    }

    public String command() {
        return command;
    }

    public List<String> params() {
        return params;
    }

    public String param(int index) {
        return index < params.size() ? params.get(index) : null;
    }

    public String param(int index, String fallback) {
        String value = param(index);
        return value == null ? fallback : value;
    }

    /** The final parameter, or "" when there are none. */
    public String trailing() {
        return params.isEmpty() ? "" : params.get(params.size() - 1);
    }

    public boolean isNumeric() {
        return command.length() == 3 && Character.isDigit(command.charAt(0));
    }

    /** Nickname part of the prefix, or the whole prefix for server prefixes. */
    public String prefixNick() {
        if (prefix == null) {
            return null;
        }
        int bang = prefix.indexOf('!');
        return bang < 0 ? prefix : prefix.substring(0, bang);
    }

    public String prefixUser() {
        if (prefix == null) {
            return null;
        }
        int bang = prefix.indexOf('!');
        int at = prefix.indexOf('@');
        return bang >= 0 && at > bang ? prefix.substring(bang + 1, at) : null;
    }

    public String prefixHost() {
        if (prefix == null) {
            return null;
        }
        int at = prefix.indexOf('@');
        return at < 0 ? null : prefix.substring(at + 1);
    }

    @Override
    public String toString() {
        return toWire();
    }

    // ------------------------------------------------------- names and casing

    /**
     * RFC 1459 casemapping: because of IRC's Scandinavian origin, {@code []\^}
     * are the uppercase forms of {@code {}|~}. Nick and channel comparisons
     * must fold through this, not plain ASCII lowercasing.
     */
    public static String fold(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            switch (c) {
                case '[' -> sb.append('{');
                case ']' -> sb.append('}');
                case '\\' -> sb.append('|');
                case '^' -> sb.append('~');
                default -> sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    public static boolean equalsFolded(String a, String b) {
        return a != null && b != null && fold(a).equals(fold(b));
    }

    private static final String NICK_SPECIALS = "[]\\`_^{|}";

    public static boolean isValidNick(String nick) {
        if (nick == null || nick.isEmpty() || nick.length() > 30) {
            return false;
        }
        char first = nick.charAt(0);
        if (!Character.isLetter(first) && NICK_SPECIALS.indexOf(first) < 0) {
            return false;
        }
        for (int i = 1; i < nick.length(); i++) {
            char c = nick.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '-' && NICK_SPECIALS.indexOf(c) < 0) {
                return false;
            }
        }
        return true;
    }

    public static boolean isValidChannel(String name) {
        if (name == null || name.length() < 2 || name.length() > 50) {
            return false;
        }
        char first = name.charAt(0);
        if (first != '#' && first != '&') {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == ' ' || c == ',' || c == '\u0007' || c < 0x20) {
                return false;
            }
        }
        return true;
    }

    public static boolean isChannelName(String name) {
        return name != null && (name.startsWith("#") || name.startsWith("&"));
    }
}
