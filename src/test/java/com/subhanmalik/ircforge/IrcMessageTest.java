package com.subhanmalik.ircforge;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrcMessageTest {

    @Test
    void parsesPrefixCommandAndTrailing() {
        IrcMessage msg = IrcMessage.parse(":alice!alice@host PRIVMSG #forge :hello there world");
        assertEquals("alice!alice@host", msg.prefix());
        assertEquals("alice", msg.prefixNick());
        assertEquals("alice", msg.prefixUser());
        assertEquals("host", msg.prefixHost());
        assertEquals("PRIVMSG", msg.command());
        assertEquals("#forge", msg.param(0));
        assertEquals("hello there world", msg.param(1));
        assertEquals("hello there world", msg.trailing());
    }

    @Test
    void parsesNumericReply() {
        IrcMessage msg = IrcMessage.parse(":irc.example 353 bob = #forge :@alice +carol bob");
        assertTrue(msg.isNumeric());
        assertEquals("353", msg.command());
        assertEquals("irc.example", msg.prefixNick());
        assertNull(msg.prefixUser());
        assertEquals("@alice +carol bob", msg.param(3));
    }

    @Test
    void commandIsUpperCased() {
        assertEquals("JOIN", IrcMessage.parse("join #x").command());
    }

    @Test
    void emptyTrailingParameterSurvives() {
        IrcMessage msg = IrcMessage.parse("TOPIC #forge :");
        assertEquals("", msg.param(1));
        assertEquals("TOPIC #forge :", msg.toWire());
    }

    @Test
    void trailingWithLeadingColonRoundTrips() {
        IrcMessage msg = IrcMessage.of("PRIVMSG", "#x", ":) smile");
        assertEquals("PRIVMSG #x ::) smile", msg.toWire());
        assertEquals(":) smile", IrcMessage.parse(msg.toWire()).param(1));
    }

    @Test
    void crlfIsStripped() {
        assertEquals("PING", IrcMessage.parse("PING :token\r\n").command());
        assertEquals("token", IrcMessage.parse("PING :token\r\n").param(0));
    }

    @Test
    void tagsParseAndUnescape() {
        IrcMessage msg = IrcMessage.parse(
                "@time=2026-12-23T11:00:00.000Z;+draft/reply=abc\\:def\\sghi;flag PRIVMSG #x :hi");
        assertEquals("2026-12-23T11:00:00.000Z", msg.tags().get("time"));
        assertEquals("abc;def ghi", msg.tags().get("+draft/reply"));
        assertTrue(msg.tags().containsKey("flag"));
        assertNull(msg.tags().get("flag"));
    }

    @Test
    void tagsRoundTripThroughWire() {
        IrcMessage msg = IrcMessage.of("PRIVMSG", "#x", "hi")
                .withTag("example.com/label", "a;b c\\d");
        IrcMessage reparsed = IrcMessage.parse(msg.toWire());
        assertEquals("a;b c\\d", reparsed.tags().get("example.com/label"));
        assertEquals("hi", reparsed.param(1));
    }

    @Test
    void unknownTagEscapeDropsBackslash() {
        IrcMessage msg = IrcMessage.parse("@k=a\\qb PING x");
        assertEquals("aqb", msg.tags().get("k"));
    }

    @Test
    void rejectsMalformedLines() {
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse(""));
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse(":onlyprefix"));
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse("@time=x"));
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse("PRIVMSG #x :a\0b"));
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse("1234 too many digits"));
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse("BAD-CMD x"));
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse("@bad_key!=v PING x"));
    }

    @Test
    void rejectsTooManyParams() {
        StringBuilder line = new StringBuilder("CMD");
        for (int i = 0; i < 16; i++) {
            line.append(" p").append(i);
        }
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse(line.toString()));
    }

    @Test
    void rejectsOverLongLineButAllowsLongTags() {
        String longText = "PRIVMSG #x :" + "a".repeat(600);
        assertThrows(IrcMessage.ParseException.class, () -> IrcMessage.parse(longText));
        String tagged = "@label=" + "a".repeat(1000) + " PING x";
        assertEquals("PING", IrcMessage.parse(tagged).command());
    }

    @Test
    void rfc1459CasemappingFoldsScandinavianPairs() {
        assertEquals("{nick|~}", IrcMessage.fold("[Nick\\^]"));
        assertTrue(IrcMessage.equalsFolded("Foo[bar]", "foo{BAR}"));
        assertFalse(IrcMessage.equalsFolded("alice", "bob"));
    }

    @Test
    void nickValidation() {
        assertTrue(IrcMessage.isValidNick("alice"));
        assertTrue(IrcMessage.isValidNick("[bot]"));
        assertTrue(IrcMessage.isValidNick("a-b_c"));
        assertFalse(IrcMessage.isValidNick("1alice"));
        assertFalse(IrcMessage.isValidNick("al ice"));
        assertFalse(IrcMessage.isValidNick("al!ce"));
        assertFalse(IrcMessage.isValidNick(""));
    }

    @Test
    void channelValidation() {
        assertTrue(IrcMessage.isValidChannel("#forge"));
        assertTrue(IrcMessage.isValidChannel("&local"));
        assertFalse(IrcMessage.isValidChannel("#"));
        assertFalse(IrcMessage.isValidChannel("forge"));
        assertFalse(IrcMessage.isValidChannel("#has space"));
        assertFalse(IrcMessage.isValidChannel("#has,comma"));
    }
}
