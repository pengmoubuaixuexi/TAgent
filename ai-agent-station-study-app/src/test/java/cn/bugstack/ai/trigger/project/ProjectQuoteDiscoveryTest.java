package cn.bugstack.ai.trigger.project;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class ProjectQuoteDiscoveryTest {
    @Test public void exactCsvRowsAndQuotedExcerptsOnly() {
        var baseline = new ProjectQuoteDiscovery.Snapshot("metrics", 2,
                "指标,结果\n平均准确率,82.7%\n实验采用一致的四折划分，每折单独计算。");
        var found = ProjectQuoteDiscovery.match(List.of(baseline), List.of("# 实验结果",
                "平均准确率,82.7%", "本次测试“采用一致的四折划分”，结果见附录。", "准确率大约是 83%。"));
        assertEquals(Map.of(
                1, List.of(new ProjectQuoteDiscovery.VerifiedQuote("metrics", 2, "平均准确率,82.7%")),
                2, List.of(new ProjectQuoteDiscovery.VerifiedQuote("metrics", 2, "采用一致的四折划分"))), found);
    }

    @Test public void ambiguousOrNumericOnlyEvidenceNeverCreatesAnAutomaticAnchor() {
        var a = new ProjectQuoteDiscovery.Snapshot("first", 1, "相同的来源原文\n样本数量100\n样本数量100\n日期\n20261207");
        var b = new ProjectQuoteDiscovery.Snapshot("second", 1, "相同的来源原文");
        assertTrue(ProjectQuoteDiscovery.match(List.of(a,b),
                List.of("> 相同的来源原文", "样本数量100", "日期", "20261207")).isEmpty());
    }
}
