package local.agent.knowledge.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;

import local.agent.knowledge.api.KnowledgeException;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DocumentTextTest {
    @Test
    void preservesCodePointsNormalizesNewlinesAndPrefersParagraphs() {
        String line = "甲".repeat(799) + "😀";
        assertThat(split("\uFEFF" + line + "乙\r\n丙\r丁")).containsExactly(line, "乙\n丙\n丁");
        String paragraph = "a".repeat(650) + "\n\n";
        String rest = "b".repeat(70) + "\n" + "c".repeat(130);
        assertThat(split(paragraph + rest)).containsExactly(paragraph, rest);
        assertThat(split("a".repeat(650) + "\n" + "b".repeat(200)))
                .containsExactly("a".repeat(650) + "\n", "b".repeat(200));
        assertThat(split(" ".repeat(800) + "末尾")).containsExactly("末尾");
        assertThat(split("a".repeat(800 * 512))).hasSize(512);
    }

    @Test
    void rejectsInvalidDocumentsWithoutTruncation() {
        for (String invalid : List.of("", "\uFEFF\t\r\n", "x\u0000", "a\u007f", "a".repeat(800 * 512 + 1))) {
            assertThat(assertThrows(KnowledgeException.class, () -> split(invalid)).code()).isEqualTo(7001);
        }
        assertThrows(KnowledgeException.class, () -> DocumentText.split(new byte[] {-61, 40}, 800, 200, 512));
        DocumentText.validateName("😀".repeat(124) + ".TXT");
        for (String name : List.of("x.txt.pdf", "../x.txt", "a\\b.txt", "x\n.md", "😀".repeat(125) + ".txt")) {
            assertThrows(KnowledgeException.class, () -> DocumentText.validateName(name));
        }
    }

    @Test
    void enforcesByteLimitDuringBothBulkAndSingleByteReads() throws IOException {
        var source = new ImportService.LimitedInput(new ByteArrayInputStream(new byte[11]), 10);
        assertThat(source.readNBytes(10)).hasSize(10);
        assertThat(assertThrows(KnowledgeException.class, source::read).code()).isEqualTo(7002);
        var bulk = new ImportService.LimitedInput(new ByteArrayInputStream(new byte[11]), 10);
        assertThat(assertThrows(KnowledgeException.class, bulk::readAllBytes).code()).isEqualTo(7002);
        var exact = new ImportService.LimitedInput(new ByteArrayInputStream(new byte[10]), 10);
        assertThat(exact.readAllBytes()).hasSize(10);
    }

    @Test
    void rejectsNonFiniteZeroOrMixedDimensions() {
        float[] valid = {1, 0};
        assertThat(EmbeddingService.dimension(List.of(valid), 1)).isEqualTo(2);
        for (var invalid : List.of(new float[2], new float[]{Float.NaN, 1}, new float[]{1}, new float[0])) {
            assertThat(assertThrows(KnowledgeException.class, () ->
                    EmbeddingService.dimension(List.of(valid, invalid), 2)).code()).isEqualTo(7011);
        }
    }

    @Test
    void partialUsageIsNeverReportedAsATotal() {
        var usage = new ImportWorker.Usage();
        assertThat(usage.total()).isNull();
        usage.add(3L);
        usage.add(2L);
        assertThat(usage.total()).isEqualTo(5L);
        usage.add(null);
        usage.add(5L);
        assertThat(usage.total()).isNull();
    }

    private List<String> split(String s) {
        return DocumentText.split(s.getBytes(UTF_8), 800, 200, 512);
    }
}
