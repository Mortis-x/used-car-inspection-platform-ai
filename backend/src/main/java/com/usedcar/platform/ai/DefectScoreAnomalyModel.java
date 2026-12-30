package com.usedcar.platform.ai;

import com.usedcar.platform.inspection.InspectionItem;

import java.util.Arrays;
import java.util.Random;

/** Conditional outlier model fitted to the upper tail of a clean reference sample. */
final class DefectScoreAnomalyModel {
    private static final int SAMPLE_SIZE = 120;
    private static final double QUANTILE = 0.95;
    private static final DefectScoreAnomalyModel DEMO = new DefectScoreAnomalyModel();

    private final int[] upperBounds = new int[4];

    private DefectScoreAnomalyModel() {
        Random random = new Random(202603);
        int[] centers = {94, 83, 73, 53};
        int[] spreads = {5, 10, 10, 12};
        for (int level = 0; level < centers.length; level++) {
            int[] observed = new int[SAMPLE_SIZE];
            for (int i = 0; i < observed.length; i++) {
                double score = centers[level] + random.nextGaussian() * spreads[level];
                observed[i] = (int) Math.round(Math.max(0, Math.min(100, score)));
            }
            Arrays.sort(observed);
            upperBounds[level] = observed[(int) Math.ceil(QUANTILE * SAMPLE_SIZE) - 1];
        }
    }

    static ReportAnomalies.Finding find(InspectionItem item) {
        Integer score = item.getScore();
        Integer level = item.getDefectLevel();
        if (score == null || level == null || level < 2 || level > 3 || score > 100) return null;
        int bound = DEMO.upperBounds[level];
        if (score <= bound) return null;
        return new ReportAnomalies.Finding("模型提示", item.getItemCode(),
                "缺陷等级 " + level + " 对应的得分为 " + score + "，高于模拟正常样本的第 95 百分位（"
                        + bound + " 分），请结合原始检测记录复核。");
    }
}
