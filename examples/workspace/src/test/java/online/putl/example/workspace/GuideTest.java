package online.putl.example.workspace;

import online.putl.harness.Harness;
import online.putl.harness.Workspace;
import online.putl.harness.resource.*;
import online.putl.harness.resource.ResourceEvent.Kind;
import org.junit.jupiter.api.Test;

import java.util.*;

import static online.putl.harness.core.RunResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class GuideTest {
    private static Guide fixture() {
        var manual = new Manual(Map.of("notes.md", """
                ## 原理
                第一行
                第二行
                ```text
                ## 代码里的标题
                ```
                ## 使用方法
                步骤一
                ## 使用限制
                步骤二
                """, "hidden.md", "## 使用秘密\n不应出现"));
        return new Guide(manual, new Manual.Reader(Set.of("notes.md")));
    }

    @Test void selectionAndCitationsStayBoundToTheSameSection() {
        try (var guide = fixture()) {
            var all = guide.browse();
            assertEquals(3, all.size());
            var first = all.get(0);
            var answer = guide.ask("这里讲了什么？", first.key());
            assertEquals(COMPLETED, answer.status());
            assertEquals(2, answer.turns());
            assertEquals("第一行\n\n第二行", answer.message());
            assertEquals(List.of(Kind.OBSERVED), answer.activity());
            assertEquals(first, guide.open(answer.citations().get(0).key()));
            assertThrows(SecurityException.class, () -> guide.ask("摘录选中章节", "hidden.md"));
        }
    }

    @Test void searchUsesTaskEvenWithAnActiveSelectionAndAsksBeforeAmbiguousReads() {
        try (var guide = fixture()) {
            var current = guide.browse().get(0);
            var answer = guide.ask("查找 方法", current.key());
            assertEquals(3, answer.turns());
            assertEquals(COMPLETED, answer.status());
            assertEquals(List.of(Kind.DISCOVERED, Kind.OBSERVED), answer.activity());
            assertEquals("步骤一", answer.message());
            var ambiguous = guide.ask("使用", "");
            assertEquals(NEEDS_INPUT, ambiguous.status());
            assertEquals(2, ambiguous.choices().size());
            assertEquals(List.of(Kind.DISCOVERED), ambiguous.activity());
            assertTrue(ambiguous.citations().isEmpty());
            assertEquals("步骤二", guide.ask("摘录选中章节", ambiguous.choices().get(1).key()).message());
            assertTrue(guide.ask("秘密", "").choices().isEmpty());
            assertEquals(NEEDS_INPUT, guide.ask("这里讲了什么？", "").status());
        }
    }

    @Test void sameTitleInOneFileKeepsItsLineAndIdentityAfterSelection() {
        var manual = new Manual(Map.of("notes.md", "## 附注\n第一处\n## 附注\n第二处"));
        try (var guide = new Guide(manual, new Manual.Reader(Set.of("notes.md")))) {
            var reply = guide.ask("查找 附注", "");
            assertEquals(NEEDS_INPUT, reply.status());
            assertEquals(List.of(1, 3), reply.choices().stream().map(Manual.Section::line).toList());
            var second = reply.choices().get(1);
            assertNotEquals(reply.choices().get(0).key(), second.key());
            var answer = guide.ask("摘录这里", second.key());
            assertEquals("第二处", answer.message());
            assertEquals(second, guide.open(answer.citations().get(0).key()));
        }
    }

    @Test void explicitMultiSelectionExecutesOneBatchAndCitesEveryOriginalInOrder() {
        try (var guide = fixture()) {
            var all = guide.browse();
            var ordered = List.of(all.get(2), all.get(0), all.get(1));
            String keys = String.join(",", ordered.stream().map(Manual.Section::key).toList());
            var reply = guide.ask("摘录这三节", keys);
            assertEquals(COMPLETED, reply.status());
            assertEquals(2, reply.turns());
            assertEquals(List.of(Kind.OBSERVED, Kind.OBSERVED, Kind.OBSERVED), reply.activity());
            assertEquals(ordered, reply.citations());
            assertTrue(reply.message().startsWith("1. 使用限制\n步骤二\n\n2. 原理"));
            assertThrows(SecurityException.class, () -> guide.ask("摘录", keys + ",unknown"));
            assertThrows(IllegalArgumentException.class, () -> guide.ask("摘录", keys + "," + all.get(1).key()));
        }
    }

    @Test void unpinnedLookupsCheckVisibilityBeforeReportingStaleEditions() {
        var manual = new Manual(Map.of("notes", "## Note\nText", "private", "## Secret\nHidden"));
        var app = Harness.builder().decisions(r -> fail()).workspace(Workspace.builder()
                .provider(Manual.PROVIDER, b -> manual).build()).build();
        try (var space = app.openWorkspace(Manual.SPACE, new Manual.Reader(Set.of("notes")))) {
            var line = Optional.of(new Selector("line", "1"));
            var id = new ResourceId(Manual.PROVIDER, "notes");
            var ui = space.resources();
            var fresh = ui.resolve(new ResourceRef(Manual.SPACE, id, Optional.empty(), line)).orElseThrow();
            assertTrue(fresh.ref().revision().isPresent());
            assertThrows(ResourceConflictException.class, () ->
                    ui.resolve(new ResourceRef(Manual.SPACE, id, Optional.of("old"), line)));
            var hidden = new ResourceId(Manual.PROVIDER, "private");
            assertTrue(ui.resolve(new ResourceRef(Manual.SPACE, hidden, Optional.of("old"), line)).isEmpty());
        }
    }

    @Test void everyPackagedSectionHasAWorkingRoundTrip() throws Exception {
        try (var guide = new Guide(Manual.load(), new Manual.Reader(Set.copyOf(Manual.FILES)))) {
            var sections = guide.browse();
            assertEquals(Manual.FILES, sections.stream().map(Manual.Section::file).distinct().toList());
            var modules = guide.ask("查找 模块装配", "");
            assertEquals(COMPLETED, modules.status());
            assertEquals("design-0.4.0.md", modules.citations().get(0).file());
            for (var section : sections) {
                var reply = guide.ask("摘录选中章节", section.key());
                assertEquals(COMPLETED, reply.status(), section.title());
                assertEquals(List.of(section), reply.citations());
                assertEquals(section.excerpt(), reply.message());
            }
        }
    }
}
