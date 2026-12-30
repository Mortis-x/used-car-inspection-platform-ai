package com.usedcar.platform.ai;

import com.usedcar.platform.evidence.dto.FieldDiff;
import com.usedcar.platform.evidence.dto.PublicVerifyResult;
import com.usedcar.platform.inspection.InspectionItem;
import com.usedcar.platform.report.InspectionReport;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

import static com.usedcar.platform.ai.InspectionTextModel.Label.*;
import static org.junit.jupiter.api.Assertions.*;

class AiEvaluationTest {
    private static final List<InspectionTextModel.Example> TEXT_HOLDOUT = List.of(
            new InspectionTextModel.Example(NORMAL, "仪表背光正常"),
            new InspectionTextModel.Example(NORMAL, "制动响应良好"),
            new InspectionTextModel.Example(NORMAL, "未见车门划伤"),
            new InspectionTextModel.Example(NORMAL, "无明显异响"),
            new InspectionTextModel.Example(NORMAL, "灯组通电工作稳定"),
            new InspectionTextModel.Example(NORMAL, "雨刷动作顺畅"),
            new InspectionTextModel.Example(DEFECT, "后门边缘有划痕"),
            new InspectionTextModel.Example(DEFECT, "后翼子板有剐蹭"),
            new InspectionTextModel.Example(DEFECT, "门框局部锈蚀"),
            new InspectionTextModel.Example(DEFECT, "油底壳轻微渗油"),
            new InspectionTextModel.Example(DEFECT, "接头线束老化"),
            new InspectionTextModel.Example(DEFECT, "前灯外壳开裂"),
            new InspectionTextModel.Example(REPAIR, "左门重新喷涂"),
            new InspectionTextModel.Example(REPAIR, "蓄电池已换新"),
            new InspectionTextModel.Example(REPAIR, "右侧门槛有钣金痕迹"),
            new InspectionTextModel.Example(REPAIR, "后保险杠已补漆"),
            new InspectionTextModel.Example(REPAIR, "检测时已换机滤"),
            new InspectionTextModel.Example(REPAIR, "雨刷总成做过更换")
    );

    @Test
    void evaluatesTextExtractionAgainstKeywordBaseline() {
        var extractor = new InspectionTextModel();
        var model = TEXT_HOLDOUT.stream().map(row -> extractor.predict(row.text()).label()).toList();
        var baseline = TEXT_HOLDOUT.stream().map(row -> InspectionTextModel.baseline(row.text())).toList();
        var expected = TEXT_HOLDOUT.stream().map(InspectionTextModel.Example::label).toList();
        printClassification("Text model", expected, model);
        printClassification("Text keyword baseline", expected, baseline);
        assertEquals(NORMAL, extractor.predict("未见车门划伤").label());
        assertEquals(DEFECT, extractor.predict("油底壳轻微渗油").label());
        assertEquals(REPAIR, extractor.predict("左门重新喷涂").label());
    }

    @Test
    void distinguishesReviewSuggestionsFromRepairActions() {
        var extractor = new InspectionTextModel();
        for (String clause : List.of("建议复查", "复查确认", "建议复检")) {
            var result = extractor.predict(clause);
            assertEquals(NORMAL, result.label(), clause);
            assertTrue(result.evidence().isEmpty(), clause);
        }
        for (String clause : List.of("左门重新喷涂", "右前门做过钣金", "检测时已换机滤", "更换电瓶", "保险杠已补漆建议复查")) {
            var result = extractor.predict(clause);
            assertEquals(REPAIR, result.label(), clause);
            assertTrue(result.evidence().stream().anyMatch(token -> token.length() == 2), clause);
        }
        assertEquals(DEFECT, extractor.predict("复查发现油底壳轻微渗油").label());
    }

    @Test
    void evaluatesResidualAgainstDepreciationBaseline() throws Exception {
        var demo = ResidualPriceModel.demo();
        evaluatePrices(demo);
        var price = new ResidualPriceModel(demo).predict(new ResidualPriceModel.Input("丰田 卡罗拉", 5, 80_000, "鄂"));
        assertTrue(price.yuan() > 0);
        assertEquals(List.of("模型截距", "车龄", "里程", "车型", "地区"),
                price.contributions().stream().map(ResidualPriceModel.Contribution::feature).toList());
        assertEquals(price.yuan(), price.contributions().stream().mapToLong(ResidualPriceModel.Contribution::yuan).sum(), 3);
        String path = System.getenv("INSPECTION_AI_PRICE_DATASET");
        if (path != null && !path.isBlank()) evaluatePrices(ResidualPriceModel.load(Path.of(path)));
    }

    @Test
    void evaluatesReportDetectionAgainstPresenceAndRangeBaseline() {
        var fixtures = List.of(
                fixture(88, "A", 88, 0, 90_000L, 110_000L, false, false),
                fixture(0, "D", 0, 0, 0L, 0L, false, false),
                fixture(79, "B", 79, 2, 20_000L, 30_000L, false, false),
                fixture(53, "D", 53, 3, 20_000L, 30_000L, false, false),
                fixture(95, "S", 95, 3, 90_000L, 110_000L, false, true),
                fixture(88, "A", null, 1, 90_000L, 110_000L, false, true),
                fixture(80, "A", 80, null, 90_000L, 110_000L, false, true),
                fixture(80, "A", 101, 0, 90_000L, 110_000L, false, true),
                fixture(95, "S", 78, 1, 90_000L, 110_000L, false, true),
                fixture(86, "D", 86, 1, 90_000L, 110_000L, false, true),
                fixture(88, "A", 88, 0, 120_000L, 80_000L, false, true),
                fixture(88, "A", 88, 0, 90_000L, 110_000L, true, true)
        );
        var detector = new java.util.function.Function<Scenario, Boolean>() {
            public Boolean apply(Scenario s) {
                return !ReportAnomalies.detect(s.report(), s.items(), s.verify()).isEmpty();
            }
        };
        List<Boolean> expected = fixtures.stream().map(Scenario::anomalous).toList();
        var predicted = fixtures.stream().map(detector).toList();
        var baseline = fixtures.stream().map(s -> !ReportAnomalies.baseline(s.report(), s.items()).isEmpty()).toList();
        printBinary("Anomaly detector", expected, predicted);
        printBinary("Anomaly presence/range baseline", expected, baseline);
        assertEquals(expected, predicted);
    }

    private static void printClassification(String label, List<InspectionTextModel.Label> expected,
                                            List<InspectionTextModel.Label> predicted) {
        long correct = 0;
        for (int i = 0; i < expected.size(); ++i) if (expected.get(i) == predicted.get(i)) correct++;
        double macroF1 = 0;
        for (var value : InspectionTextModel.Label.values()) {
            double[] metrics = binary(expected, predicted, value::equals);
            macroF1 += metrics[2] / InspectionTextModel.Label.values().length;
            System.out.printf(Locale.ROOT, "%s %s precision=%.4f recall=%.4f F1=%.4f%n",
                    label, value, metrics[0], metrics[1], metrics[2]);
        }
        System.out.printf(Locale.ROOT, "%s n=%d accuracy=%.4f macroF1=%.4f%n",
                label, expected.size(), (double) correct / expected.size(), macroF1);
    }

    private static void printBinary(String label, List<Boolean> expected, List<Boolean> predicted) {
        double[] metrics = binary(expected, predicted, Boolean.TRUE::equals);
        System.out.printf(Locale.ROOT, "%s n=%d precision=%.4f recall=%.4f F1=%.4f%n",
                label, expected.size(), metrics[0], metrics[1], metrics[2]);
    }

    private static <T> double[] binary(List<T> expected, List<T> predicted, Predicate<T> positive) {
        int tp = 0, fp = 0, fn = 0;
        for (int i = 0; i < expected.size(); i++) {
            boolean label = positive.test(expected.get(i));
            boolean prediction = positive.test(predicted.get(i));
            if (prediction && label) tp++;
            if (prediction && !label) fp++;
            if (!prediction && label) fn++;
        }
        double precision = tp + fp == 0 ? 0 : (double) tp / (tp + fp);
        double recall = tp + fn == 0 ? 0 : (double) tp / (tp + fn);
        return new double[]{precision, recall, precision + recall == 0 ? 0 : 2 * precision * recall / (precision + recall)};
    }

    private static void evaluatePrices(ResidualPriceModel.Dataset dataset) {
        var model = new ResidualPriceModel(dataset);
        printErrors("Price model", dataset, x -> model.predict(x).yuan());
        printErrors("Price depreciation baseline", dataset, model::baseline);
    }

    private static void printErrors(String label, ResidualPriceModel.Dataset dataset,
                                    ToDoubleFunction<ResidualPriceModel.Input> predictor) {
        double ae = 0;
        double se = 0;
        for (var row : dataset.test()) {
            double error = predictor.applyAsDouble(row.input()) - row.yuan();
            ae += Math.abs(error);
            se += error * error;
        }
        int size = dataset.test().size();
        System.out.printf(Locale.ROOT, "%s train=%d test=%d MAE=%.2f RMSE=%.2f yuan%n", label,
                dataset.train().size(), size, ae / size, Math.sqrt(se / size));
    }

    private record Scenario(InspectionReport report, List<InspectionItem> items,
                            PublicVerifyResult verify, boolean anomalous) {}

    private static Scenario fixture(Integer total, String grade, Integer score, Integer level, long low,
                                    long high, boolean mismatch, boolean anomalous) {
        var report = new InspectionReport();
        report.setTotalScore(total);
        report.setGrade(grade);
        report.setPriceLow(low);
        report.setPriceHigh(high);
        var item = new InspectionItem();
        item.setItemCode("E01");
        item.setCategory("EXTERIOR");
        item.setScore(score);
        item.setDefectLevel(level);
        PublicVerifyResult verification = mismatch ? new PublicVerifyResult("TEST", false, "报告备注与存证不一致",
                null, null, null, null, null, null, null, null, null, null, List.of(),
                List.of(new FieldDiff("items[0].remark", "原文", "发生变化"))) : null;
        return new Scenario(report, List.of(item), verification, anomalous);
    }
}
