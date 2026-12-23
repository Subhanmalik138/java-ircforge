# IrcForge — IRC Protocol Codec, Client & Server (Java)

A zero-dependency implementation of the IRC wire protocol (RFC 2812) with
IRCv3 message tags: a strict message codec, a transport-free server core, a
transport-free client core, and a CLI that can dissect lines, validate
transcripts, run a real TCP server, or connect as a client.

IRC looks trivial — it's just lines of text — until you hit the details:
the 512-byte line limit, trailing parameters, numeric replies, channel
modes, and RFC 1459 casemapping, where `[Nick\]` and `{nick|}` are the
*same* nickname because of the protocol's Scandinavian origins. IrcForge
implements those details properly and tests them.

## Design decisions

- **Transport-free cores.** `IrcServer` turns one inbound line into a list
  of outbound lines; `IrcClient` folds server lines into typed events and
  tracked state. Sockets live only in `Main`, so every protocol rule —
  registration, modes, error numerics — is unit-tested without a network,
  and the demo runs two clients against the server in memory.
- **Strict codec, honest errors.** `IrcMessage.parse` rejects control
  characters, over-long lines (510 bytes plus an optional 8191-byte IRCv3
  tag block), more than 15 parameters, malformed commands, and tag keys
  outside the IRCv3 grammar. Tag values are stored unescaped and
  re-escaped on the wire (`\:`, `\s`, `\\`, `\r`, `\n`).
- **Casemapping everywhere.** Nick and channel identity always goes
  through RFC 1459 folding (`[]\^` ≡ `{}|~`), so duplicate-nick checks,
  channel lookups, and WHOIS agree with real networks.
- **Real numerics.** The server answers with the actual RFC reply codes —
  001–004 welcome burst, 331/332 topic, 353/366 names, 401/403/404/421/
  431/432/433/441/442/451/461/462/471/472/473/475/482 errors — including
  the rule that `NOTICE` never generates error replies (that's how you
  avoid bot reply loops).
- **Channel modes that bite.** `i` invite-only (with `INVITE`), `k` key,
  `l` limit, `m` moderated (voice with `+v`), `n` no outside messages,
  `t` topic lock, `o` operator. The channel creator starts as op; `MODE`
  queries mask the key from non-members.

## Commands

```text
ircforge demo                        two in-memory clients, scripted transcript
ircforge parse [--json] "<line>"     dissect one wire line
ircforge encode COMMAND [params...]  build a wire line
ircforge check [file|-]              validate a transcript (exit 1 on errors)
ircforge serve [--port 6667]         run the TCP server
ircforge connect host port nick      interactive client (/join, /msg, /quit)
```

Example:

```console
$ java -jar out/ircforge.jar parse ':alice!alice@host PRIVMSG #forge :hello there'
prefix:  alice!alice@host (nick=alice, user=alice, host=host)
command: PRIVMSG
param[0]: #forge
param[1]: hello there
wire:    :alice!alice@host PRIVMSG #forge :hello there

$ java -jar out/ircforge.jar check examples/transcript.txt
OK: 15 lines checked, no errors
```

## Build & test

Requires JDK 17+. No runtime dependencies; tests use JUnit 5 (the build
script downloads the standalone jar once if it isn't present).

```bash
./build.sh        # compile + build out/ircforge.jar
./build.sh test   # compile + run the test suite
java -jar out/ircforge.jar demo
```

## Project layout

```text
src/main/java/com/subhanmalik/ircforge/
  IrcMessage.java   wire codec, IRCv3 tags, casemapping, name validation
  IrcServer.java    server core: sessions, channels, modes, numerics
  IrcClient.java    client core: command builders, events, tracked state
  Main.java         CLI: demo/parse/encode/check/serve/connect
src/test/java/com/subhanmalik/ircforge/
  IrcMessageTest.java  IrcServerTest.java  IrcClientTest.java
examples/transcript.txt
```

## Tech stack

Java 17, standard library only (`java.net` sockets for serve/connect),
JUnit 5 for tests.

## License

MIT — see [LICENSE](LICENSE).
