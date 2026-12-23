package com.subhanmalik.ircforge;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrcClientTest {

    @Test
    void registrationLines() {
        IrcClient client = new IrcClient();
        List<String> lines = client.registrationLines("alice", "alice", "Alice Liddell");
        assertEquals(List.of("NICK alice", "USER alice 0 * :Alice Liddell"), lines);
        assertThrows(IllegalArgumentException.class,
                () -> client.registrationLines("9bad", "x", "y"));
    }

    @Test
    void outboundBuildersValidate() {
        IrcClient client = new IrcClient();
        assertEquals("JOIN #forge", client.join("#forge"));
        assertEquals("JOIN #vault secret", client.join("#vault", "secret"));
        assertEquals("PRIVMSG #forge :hello world", client.privmsg("#forge", "hello world"));
        assertEquals("PRIVMSG bob :\u0001VERSION\u0001", client.ctcp("bob", "VERSION", null));
        assertEquals("PRIVMSG #forge :\u0001ACTION waves\u0001",
                client.ctcp("#forge", "ACTION", "waves"));
        assertThrows(IllegalArgumentException.class, () -> client.join("notachannel"));
        assertThrows(IllegalArgumentException.class, () -> client.privmsg("#x", "two\nlines"));
    }

    @Test
    void pingIsAnsweredWithPong() {
        IrcClient client = new IrcClient();
        assertEquals(List.of("PONG :abc123"), client.onLine("PING :abc123"));
    }

    @Test
    void welcomeMarksRegistered() {
        IrcClient client = new IrcClient();
        client.registrationLines("alice", "alice", "Alice");
        assertFalse(client.isRegistered());
        client.onLine(":ircforge.local 001 alice :Welcome");
        assertTrue(client.isRegistered());
        assertEquals(IrcClient.EventType.WELCOME, client.events().get(0).type());
    }

    @Test
    void tracksChannelsNamesAndTopic() {
        IrcClient client = new IrcClient();
        client.registrationLines("alice", "alice", "Alice");
        client.onLine(":ircforge.local 001 alice :Welcome");
        client.onLine(":alice!alice@localhost JOIN #forge");
        client.onLine(":ircforge.local 332 alice #forge :shipping today");
        client.onLine(":ircforge.local 353 alice = #forge :@alice +bob carol");
        assertEquals(java.util.Set.of("#forge"), client.channels());
        assertEquals("shipping today", client.topic("#FORGE"));
        assertEquals("@", client.channelNames("#forge").get("alice"));
        assertEquals("+", client.channelNames("#forge").get("bob"));
        assertEquals("", client.channelNames("#forge").get("carol"));
    }

    @Test
    void partQuitAndKickUpdateState() {
        IrcClient client = new IrcClient();
        client.registrationLines("alice", "alice", "Alice");
        client.onLine(":alice!alice@localhost JOIN #forge");
        client.onLine(":ircforge.local 353 alice = #forge :@alice bob");
        client.onLine(":bob!bob@localhost PART #forge :later");
        assertFalse(client.channelNames("#forge").containsKey("bob"));
        client.onLine(":op!op@localhost KICK #forge alice :out");
        assertTrue(client.channels().isEmpty());
        assertTrue(client.channelNames("#forge").isEmpty());
    }

    @Test
    void nickChangeRenamesInNamesAndSelf() {
        IrcClient client = new IrcClient();
        client.registrationLines("alice", "alice", "Alice");
        client.onLine(":alice!alice@localhost JOIN #forge");
        client.onLine(":ircforge.local 353 alice = #forge :@alice bob");
        client.onLine(":bob!bob@localhost NICK bobby");
        assertTrue(client.channelNames("#forge").containsKey("bobby"));
        client.onLine(":alice!alice@localhost NICK alicia");
        assertEquals("alicia", client.nick());
    }

    @Test
    void messageEventsCarrySourceTargetText() {
        IrcClient client = new IrcClient();
        client.onLine(":bob!bob@localhost PRIVMSG #forge :hello all");
        IrcClient.Event event = client.events().get(0);
        assertEquals(IrcClient.EventType.PRIVMSG, event.type());
        assertEquals("bob", event.source());
        assertEquals("#forge", event.target());
        assertEquals("hello all", event.text());
    }

    /** Client and server cores interoperate over an in-memory wire. */
    @Test
    void clientServerRoundTrip() {
        IrcServer server = new IrcServer();
        IrcClient alice = new IrcClient();
        IrcClient bob = new IrcClient();
        int aliceId = server.connect();
        int bobId = server.connect();

        pump(server, aliceId, alice, alice.registrationLines("alice", "alice", "Alice"));
        pump(server, bobId, bob, bob.registrationLines("bob", "bob", "Bob"));
        assertTrue(alice.isRegistered());
        assertTrue(bob.isRegistered());

        pump(server, aliceId, alice, List.of(alice.join("#forge")));
        // bob's join must also be delivered to alice: route by session id
        List<IrcServer.Outbound> joinOut = server.handle(bobId, bob.join("#forge"));
        deliver(joinOut, aliceId, alice);
        deliver(joinOut, bobId, bob);
        assertEquals(java.util.Set.of("#forge"), bob.channels());
        assertEquals("@", bob.channelNames("#forge").get("alice"));

        List<IrcServer.Outbound> msgOut = server.handle(bobId, bob.privmsg("#forge", "hi alice"));
        deliver(msgOut, aliceId, alice);
        IrcClient.Event last = alice.events().get(alice.events().size() - 1);
        assertEquals(IrcClient.EventType.PRIVMSG, last.type());
        assertEquals("hi alice", last.text());
    }

    private void pump(IrcServer server, int sessionId, IrcClient client, List<String> lines) {
        for (String line : lines) {
            deliver(server.handle(sessionId, line), sessionId, client);
        }
    }

    private void deliver(List<IrcServer.Outbound> out, int sessionId, IrcClient client) {
        for (IrcServer.Outbound o : out) {
            if (o.sessionId() == sessionId) {
                client.onLine(o.line());
            }
        }
    }
}
