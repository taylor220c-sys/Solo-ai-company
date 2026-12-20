package local.agent.knowledge.service;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import local.agent.knowledge.api.KnowledgeException;

final class DocumentText {
    static void validateName(String name) {
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 128
                || name.codePoints().anyMatch(Character::isISOControl)
                || name.contains("/") || name.contains("\\") || name.contains(":")) {
            throw new KnowledgeException(7001);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".txt") && !lower.endsWith(".md")) throw new KnowledgeException(7001);
    }

    static List<String> split(byte[] data, int size, int lookback, int maxChunks) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException malformed) {
            throw new KnowledgeException(7001);
        }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (text.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')) {
            throw new KnowledgeException(7001);
        }

        var result = new ArrayList<String>();
        int remaining = text.codePointCount(0, text.length());
        for (int start = 0; start < text.length();) {
            int end = text.length();
            if (remaining > size) {
                end = text.offsetByCodePoints(start, size);
                int first = text.offsetByCodePoints(end, -Math.min(size, lookback));
                // Bound the backwards scan too, even when the entire document is a single line.
                int line = -1;
                for (int i = end - 1; i >= first; i--) {
                    if (text.charAt(i) != '\n') continue;
                    if (i > start && text.charAt(i - 1) == '\n') {
                        line = i;
                        break;
                    }
                    if (line < 0) line = i;
                }
                if (line >= 0) end = line + 1;
            }
            String part = text.substring(start, end);
            if (!part.isBlank()) {
                if (result.size() == maxChunks) throw new KnowledgeException(7001);
                result.add(part);
            }
            remaining -= text.codePointCount(start, end);
            start = end;
        }
        if (result.isEmpty()) throw new KnowledgeException(7001);
        return result;
    }
}
