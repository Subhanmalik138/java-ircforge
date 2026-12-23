package com.subhanmalik.ircforge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrcServerTest {

    private IrcServer server;
    private int alice;
    private int bob;

    @BeforeEach
    void setUp() {
        server = new IrcServer();
        alice = register("alice", "Alice Liddell");
        bob = register("bob", "Bob Builder");
    }

    private int register(String nick, String realName) {
        int id = server.connect();
        server.handle(id, "NICK " + nick);
        server.handle(id, "USER " + nick + " 0 * :" + realName);
        return id;
    }

    private List<String> linesFor(List<IrcServer.Outbound> out, int sessionId) {
        return out.stream().filter(o -> o.sessionId() == sessionId).map(IrcServer.Outbound::line).toList();
    }

    private boolean anyLine(List<IrcServer.Outbound> out, int sessionId, String needle) {
        return linesFor(out, sessionId).stream().anyMatch(l -> l.contains(needle));
    }

    @Test
    void registrationSendsWelcomeBurstAndMotd() {
        IrcServer fresh = new IrcServer();
        int id = fresh.connect();
        assertTrue(fresh.handle(id, "NICK carol").isEmpty());
        List<IrcServer.Outbound> out = fresh.handle(id, "USER carol 0 * :Carol");
        assertTrue(anyLine(out, id, " 001 carol :Welcome"));
        assertTrue(anyLine(out, id, " 002 carol "));
        assertTrue(anyLine(out, id, " 004 carol "));
        assertTrue(anyLine(out, id, " 375 carol "));
        assertTrue(anyLine(out, id, " 376 carol "));
        assertTrue(fresh.isRegistered(id));
    }

    @Test
    void commandsBeforeRegistrationGet451() {
        int id = server.connect();
        List<IrcServer.Outbound> out = server.handle(id, "JOIN #forge");
        assertTrue(anyLine(out, id, " 451 "));
    }

    @Test
    void duplicateNickRejectedWithCasemapping() {
        int id = server.connect();
        List<IrcServer.Outbound> out = server.handle(id, "NICK ALICE");
        assertTrue(anyLine(out, id, " 433 "));
        int id2 = server.connect();
        server.handle(id2, "NICK Foo[bar]");
        int id3 = server.connect();
        assertTrue(anyLine(server.handle(id3, "NICK foo{bar}"), id3, " 433 "));
    }

    @Test
    void badNickAndMissingNickNumerics() {
        int id = server.connect();
        assertTrue(anyLine(server.handle(id, "NICK 9lives"), id, " 432 "));
        assertTrue(anyLine(server.handle(id, "NICK"), id, " 431 "));
    }

    @Test
    void joinCreatesChannelWithCreatorOpAndNames() {
        List<IrcServer.Outbound> out = server.handle(alice, "JOIN #forge");
        assertTrue(anyLine(out, alice, ":alice!alice@localhost JOIN #forge"));
        assertTrue(anyLine(out, alice, " 331 alice #forge"));
        assertTrue(anyLine(out, alice, " 353 alice = #forge :@alice"));
        assertTrue(anyLine(out, alice, " 366 alice #forge"));
        assertEquals(1, server.channelCount());
    }

    @Test
    void secondJoinerSeesTopicAndBothNames() {
        server.handle(alice, "JOIN #forge");
        server.handle(alice, "TOPIC #forge :shipping today");
        List<IrcServer.Outbound> out = server.handle(bob, "JOIN #forge");
        assertTrue(anyLine(out, bob, " 332 bob #forge :shipping today"));
        assertTrue(anyLine(out, bob, " 353 bob = #forge :@alice bob"));
        assertTrue(anyLine(out, alice, ":bob!bob@localhost JOIN #forge"));
    }

    @Test
    void channelMessageRelaysToOthersNotSender() {
        server.handle(alice, "JOIN #forge");
        server.handle(bob, "JOIN #forge");
        List<IrcServer.Outbound> out = server.handle(bob, "PRIVMSG #forge :hello all");
        assertTrue(anyLine(out, alice, "PRIVMSG #forge :hello all"));
        assertTrue(linesFor(out, bob).isEmpty());
    }

    @Test
    void directMessageAndUnknownNick() {
        List<IrcServer.Outbound> out = server.handle(alice, "PRIVMSG bob :psst");
        assertTrue(anyLine(out, bob, ":alice!alice@localhost PRIVMSG bob :psst"));
        assertTrue(anyLine(server.handle(alice, "PRIVMSG nobody :hi"), alice, " 401 "));
        assertTrue(anyLine(server.handle(alice, "PRIVMSG bob"), alice, " 412 "));
        assertTrue(anyLine(server.handle(alice, "PRIVMSG"), alice, " 411 "));
    }

    @Test
    void noticeErrorsAreSilent() {
        assertTrue(server.handle(alice, "NOTICE nobody :hi").isEmpty());
        assertTrue(server.handle(alice, "NOTICE #nope :hi").isEmpty());
    }

    @Test
    void noOutsideMessagesByDefault() {
        server.handle(alice, "JOIN #forge");
        List<IrcServer.Outbound> out = server.handle(bob, "PRIVMSG #forge :let me in");
        assertTrue(anyLine(out, bob, " 404 "));
        assertTrue(linesFor(out, alice).isEmpty());
    }

    @Test
    void moderatedChannelNeedsVoice() {
        server.handle(alice, "JOIN #forge");
        server.handle(bob, "JOIN #forge");
        server.handle(alice, "MODE #forge +m");
        assertTrue(anyLine(server.handle(bob, "PRIVMSG #forge :hi"), bob, " 404 "));
        server.handle(alice, "MODE #forge +v bob");
        List<IrcServer.Outbound> out = server.handle(bob, "PRIVMSG #forge :hi again");
        assertTrue(anyLine(out, alice, "PRIVMSG #forge :hi again"));
    }

    @Test
    void topicLockNeedsOp() {
        server.handle(alice, "JOIN #forge");
        server.handle(bob, "JOIN #forge");
        assertTrue(anyLine(server.handle(bob, "TOPIC #forge :mine now"), bob, " 482 "));
        server.handle(alice, "MODE #forge -t");
        List<IrcServer.Outbound> out = server.handle(bob, "TOPIC #forge :mine now");
        assertTrue(anyLine(out, alice, "TOPIC #forge :mine now"));
    }

    @Test
    void inviteOnlyKeyAndLimitModes() {
        server.handle(alice, "JOIN #vault");
        server.handle(alice, "MODE #vault +i");
        assertTrue(anyLine(server.handle(bob, "JOIN #vault"), bob, " 473 "));
        List<IrcServer.Outbound> invite = server.handle(alice, "INVITE bob #vault");
        assertTrue(anyLine(invite, alice, " 341 "));
        assertTrue(anyLine(invite, bob, "INVITE bob #vault"));
        assertTrue(anyLine(server.handle(bob, "JOIN #vault"), bob, "JOIN #vault"));

        server.handle(alice, "JOIN #locked");
        server.handle(alice, "MODE #locked +kl secret 1");
        int carol = register("carol", "Carol");
        assertTrue(anyLine(server.handle(carol, "JOIN #locked wrong"), carol, " 475 "));
        assertTrue(anyLine(server.handle(carol, "JOIN #locked secret"), carol, " 471 "));
    }

    @Test
    void modeQueryHidesKeyFromNonMembers() {
        server.handle(alice, "JOIN #locked");
        server.handle(alice, "MODE #locked +k secret");
        assertTrue(anyLine(server.handle(alice, "MODE #locked"), alice, " 324 alice #locked +ntk secret"));
        assertTrue(anyLine(server.handle(bob, "MODE #locked"), bob, " 324 bob #locked +ntk *"));
    }

    @Test
    void kickRequiresOpAndRemovesMember() {
        server.handle(alice, "JOIN #forge");
        server.handle(bob, "JOIN #forge");
        assertTrue(anyLine(server.handle(bob, "KICK #forge alice :bye"), bob, " 482 "));
        List<IrcServer.Outbound> out = server.handle(alice, "KICK #forge bob :too loud");
        assertTrue(anyLine(out, bob, "KICK #forge bob :too loud"));
        assertTrue(anyLine(server.handle(bob, "PRIVMSG #forge :still here?"), bob, " 404 "));
    }

    @Test
    void partAndEmptyChannelCleanup() {
        server.handle(alice, "JOIN #forge");
        server.handle(bob, "JOIN #forge");
        List<IrcServer.Outbound> out = server.handle(bob, "PART #forge :later");
        assertTrue(anyLine(out, alice, "PART #forge :later"));
        assertTrue(anyLine(server.handle(bob, "PART #forge"), bob, " 442 "));
        server.handle(alice, "PART #forge");
        assertEquals(0, server.channelCount());
    }

    @Test
    void whoisReportsUserChannelsAndAway() {
        server.handle(alice, "JOIN #forge");
        server.handle(alice, "AWAY :at lunch");
        List<IrcServer.Outbound> out = server.handle(bob, "WHOIS alice");
        assertTrue(anyLine(out, bob, " 311 bob alice alice localhost * :Alice Liddell"));
        assertTrue(anyLine(out, bob, " 319 bob alice :@#forge"));
        assertTrue(anyLine(out, bob, " 301 bob alice :at lunch"));
        assertTrue(anyLine(out, bob, " 318 bob alice"));
        // messaging an away user reports 301 back to the sender
        assertTrue(anyLine(server.handle(bob, "PRIVMSG alice :hi"), bob, " 301 "));
    }

    @Test
    void nickChangeBroadcastsToSharedChannels() {
        server.handle(alice, "JOIN #forge");
        server.handle(bob, "JOIN #forge");
        List<IrcServer.Outbound> out = server.handle(bob, "NICK bobby");
        assertTrue(anyLine(out, alice, ":bob!bob@localhost NICK bobby"));
        assertTrue(anyLine(out, bob, "NICK bobby"));
        assertTrue(anyLine(server.handle(alice, "PRIVMSG bobby :hi"), bob, "PRIVMSG bobby :hi"));
    }

    @Test
    void pingPongAndUnknownCommand() {
        assertTrue(anyLine(server.handle(alice, "PING :token123"), alice, "PONG ircforge.local :token123"));
        assertTrue(anyLine(server.handle(alice, "FROBNICATE x"), alice, " 421 "));
        assertTrue(anyLine(server.handle(alice, "this is not irc"), alice, " 421 "));
    }

    @Test
    void quitBroadcastsAndCloses() {
        server.handle(alice, "JOIN #forge");
        server.handle(bob, "JOIN #forge");
        List<IrcServer.Outbound> out = server.handle(bob, "QUIT :gone fishing");
        assertTrue(anyLine(out, alice, ":bob!bob@localhost QUIT :gone fishing"));
        assertTrue(out.stream().anyMatch(o -> o.sessionId() == bob && o.closeAfter()));
        assertEquals(1, server.sessionCount());
        assertTrue(server.handle(bob, "PING x").isEmpty());
    }

    @Test
    void listShowsChannels() {
        server.handle(alice, "JOIN #forge");
        server.handle(alice, "TOPIC #forge :shipping");
        List<IrcServer.Outbound> out = server.handle(bob, "LIST");
        assertTrue(anyLine(out, bob, " 322 bob #forge 1 :shipping"));
        assertTrue(anyLine(out, bob, " 323 "));
    }
}
