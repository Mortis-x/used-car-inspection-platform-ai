package com.usedcar.platform.ai;

import com.usedcar.platform.evidence.dto.PublicVerifyResult;
import com.usedcar.platform.inspection.InspectionItem;
import com.usedcar.platform.report.InspectionReport;
import com.usedcar.platform.scoring.ScoringEngine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

final class ReportAnomalies {
    record Finding(String type, String field, String explanation) {}

    private ReportAnomalies() {}

    static List<Finding> baseline(InspectionReport report, List<InspectionItem> items) {
        List<Finding> result = new ArrayList<>();
        if (items.isEmpty()) result.add(new Finding("缺失", "检测明细", "没有可供核对的检测项。"));
        if (report.getTotalScore() == null || report.getGrade() == null
                || report.getPriceLow() == null || report.getPriceHigh() == null) {
            result.add(new Finding("缺失", "报告汇总", "总分、等级或估价区间未填写。"));
        }
        if (outside(report.getTotalScore(), 100)) {
            result.add(new Finding("逻辑冲突", "报告总分", "总分必须在 0 到 100 之间。"));
        }
        for (InspectionItem item : items) {
            String code = item.getItemCode();
            if (code == null || code.isBlank() || item.getCategory() == null
                    || item.getScore() == null || item.getDefectLevel() == null) {
                result.add(new Finding("缺失", code, "检测项编码、类别、分数或缺陷等级缺失。"));
            }
            if (outside(item.getScore(), 100) || outside(item.getDefectLevel(), 3)) {
                result.add(new Finding("逻辑冲突", code, "检测项分数或缺陷等级越界。"));
            }
        }
        return result;
    }

    static List<Finding> detect(InspectionReport report, List<InspectionItem> items, PublicVerifyResult verification) {
        List<Finding> result = baseline(report, items);
        Set<String> codes = new HashSet<>();
        for (InspectionItem item : items) {
            if (item.getItemCode() != null && !codes.add(item.getItemCode())) {
                result.add(new Finding("逻辑冲突", item.getItemCode(), "同一报告出现重复检测项编码。"));
            }
        }
        for (InspectionItem item : items) {
            Finding caution = DefectScoreAnomalyModel.find(item);
            if (caution != null) result.add(caution);
        }
        Long low = report.getPriceLow();
        Long high = report.getPriceHigh();
        if (low != null && high != null && (low < 0 || low > high)) {
            result.add(new Finding("逻辑冲突", "估价区间", "下限为负或高于上限。"));
        }
        if (items.stream().allMatch(item -> item.getCategory() != null
                && item.getScore() != null && !outside(item.getScore(), 100)) && !items.isEmpty()) {
            try {
                var score = ScoringEngine.score(items);
                if (!Objects.equals(report.getTotalScore(), score.totalScore())
                        || !Objects.equals(report.getGrade(), score.grade())) {
                    result.add(new Finding("逻辑冲突", "总分与等级", "按当前明细重算应为 " + score.totalScore()
                            + " 分 / " + score.grade() + "，与报告汇总不一致。"));
                }
            } catch (IllegalStateException ex) {
                result.add(new Finding("逻辑冲突", "检测项类别", ex.getMessage()));
            }
        }
        if (verification != null && !verification.valid()) {
            List<String> fields = verification.diffs() == null ? List.of()
                    : verification.diffs().stream().map(diff -> diff.field()).toList();
            result.add(new Finding("存证异常", fields.isEmpty() ? "报告存证" : String.join("、", fields),
                    verification.message()));
        }
        return result;
    }

    private static boolean outside(Integer value, int maximum) {
        return value != null && (value < 0 || value > maximum);
    }
}
