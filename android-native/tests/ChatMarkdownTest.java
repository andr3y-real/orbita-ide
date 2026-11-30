package com.orbita.ide;

import static com.orbita.ide.OrbitChatMarkdown.Style.*;

public final class ChatMarkdownTest {
    public static void main(String[] args) {
        OrbitChatMarkdown reply = OrbitChatMarkdown.parse(
                "### O que mudou\r\n- **Hyper (`E`)** dobra a cadência.\n"
                        + "  - `Dasher` mira antes de avançar.\n"
                        + "1. Abra [o jogo](http://localhost:8080).\n"
                        + "> *Teste o modo manual.*\n"
                        + "Ou abra **http://localhost:8080**.\n");
        expect(reply.text.equals("O que mudou\n• Hyper (E) dobra a cadência.\n"
                + "• Dasher mira antes de avançar.\n"
                + "1. Abra o jogo.\nTeste o modo manual.\nOu abra http://localhost:8080.\n"), reply.text);
        checkRun(reply, HEADING, "O que mudou", 3, null);
        checkRun(reply, BOLD, "Hyper (E)", 0, null);
        checkRun(reply, CODE, "E", 0, null);
        checkRun(reply, LIST, "• Dasher mira antes de avançar.", 1, null);
        checkRun(reply, LINK, "o jogo", 0, "http://localhost:8080");
        checkRun(reply, LINK, "http://localhost:8080", 0, "http://localhost:8080");
        checkRun(reply, QUOTE, "Teste o modo manual.", 0, null);
        checkRun(reply, ITALIC, "Teste o modo manual.", 0, null);

        OrbitChatMarkdown literal = OrbitChatMarkdown.parse(
                "Use `**literal**`, a * b e player_speed. \\* Fora. **Aberto");
        expect(literal.text.equals("Use **literal**, a * b e player_speed. * Fora. **Aberto"), literal.text);
        checkRun(literal, CODE, "**literal**", 0, null);
        expect(literal.runs.size() == 1, "Marcação literal foi interpretada como estilo.");
        OrbitChatMarkdown links = OrbitChatMarkdown.parse("Veja http://localhost:8080! [x](javascript:alert(1))");
        checkRun(links, LINK, "http://localhost:8080", 0, "http://localhost:8080");
        expect(links.runs.size() == 1, "Apenas URLs HTTP ou HTTPS devem virar links.");

        OrbitChatMarkdown grounded = OrbitChatMarkdown.parse(
                "Ou localhost:8000, 127.0.0.1:5173/docs?x=1 e a fonte [2].");
        checkRun(grounded, LINK, "localhost:8000", 0, "http://localhost:8000");
        checkRun(grounded, LINK, "127.0.0.1:5173/docs?x=1", 0, "http://127.0.0.1:5173/docs?x=1");
        checkRun(grounded, CITATION, "[2]", 2, null);

        System.out.println("Chat Markdown checks passed.");
    }

    private static void checkRun(OrbitChatMarkdown parsed, OrbitChatMarkdown.Style style,
                                 String text, int level, String target) {
        for (OrbitChatMarkdown.Run run : parsed.runs) {
            if (run.style == style && run.level == level && java.util.Objects.equals(run.target, target)
                    && parsed.text.substring(run.start, run.end).equals(text)) return;
        }
        throw new AssertionError("Formatação ausente: " + style + " " + text);
    }

    private static void expect(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
