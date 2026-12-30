package com.usedcar.platform.ai;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class InspectionTextModel {
    enum Label { NORMAL, DEFECT, REPAIR }

    record Example(Label label, String text) {}
    record Prediction(Label label, List<String> evidence) {}

    private static final Pattern NEGATED = Pattern.compile("^(?:未见|未发现|未检测到|无明显|没有|未进行|从未|无)(?!法|效|需)");
    private static final Pattern REPAIR = Pattern.compile("维修|修复|更换|补漆|钣金|翻新|修补");
    private static final Pattern DEFECT = Pattern.compile("划痕|磨损|漏油|锈蚀|裂纹|凹陷|异响|破损");
    private static final List<Example> TRAINING = List.of(
            new Example(Label.NORMAL, "制动正常 表面完好 无异响 状态良好 检查通过 灯光正常 功能正常 未见异常"),
            new Example(Label.NORMAL, "仪表各指示灯均正常 启动顺畅 密封良好 无异常 工作稳定 运转平稳"),
            new Example(Label.DEFECT, "漆面划痕 左门划伤 轮胎磨损 发动机漏油 底盘锈蚀 风挡裂纹 保险杠凹陷 转向异响"),
            new Example(Label.DEFECT, "灯罩开裂 门板变形 局部渗油 电瓶亏电 线束老化 密封胶破损 座椅污渍 边缘剐蹭"),
            new Example(Label.REPAIR, "更换电瓶 右门已喷漆 喷涂痕迹 钣金修复 更换机滤 保险杠补漆 更换刹车片"),
            new Example(Label.REPAIR, "已换新轮胎 已修补玻璃 做过钣金 重新喷涂 左翼子板维修 雨刷更换 凹坑已修复")
    );

    private final Map<Label, Map<String, Integer>> frequencies = new EnumMap<>(Label.class);
    private final Map<Label, Integer> totals = new EnumMap<>(Label.class);
    private final int vocabularySize;

    InspectionTextModel() {
        Map<String, Boolean> vocabulary = new HashMap<>();
        for (Example example : TRAINING) {
            var counts = frequencies.computeIfAbsent(example.label(), key -> new HashMap<>());
            for (String term : example.text().split(" ")) {
                for (String token : tokens(term)) {
                    counts.merge(token, 1, Integer::sum);
                    totals.merge(example.label(), 1, Integer::sum);
                    vocabulary.put(token, true);
                }
            }
        }
        vocabularySize = vocabulary.size();
    }

    Prediction predict(String clause) {
        if (NEGATED.matcher(clause).find()) {
            return new Prediction(Label.NORMAL, List.of());
        }
        Map<Label, Double> scores = new EnumMap<>(Label.class);
        List<String> known = tokens(clause).stream()
                .filter(t -> frequencies.values().stream().anyMatch(f -> f.containsKey(t))).toList();
        if (known.isEmpty()) {
            return new Prediction(Label.NORMAL, List.of());
        }
        // Single characters such as “复” in “复查” do not identify a repair action.
        boolean repairEvidence = known.stream().anyMatch(this::supportsRepair);
        for (Label label : Label.values()) {
            if (label == Label.REPAIR && !repairEvidence) continue;
            double score = 0;
            for (String token : known) {
                score += logProbability(label, token);
            }
            scores.put(label, score);
        }
        Label best = scores.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
        if (best == Label.NORMAL) {
            return new Prediction(Label.NORMAL, List.of());
        }
        List<String> evidence = known.stream().distinct()
                .filter(t -> best == Label.REPAIR ? supportsRepair(t)
                        : frequencies.get(best).containsKey(t) && logProbability(best, t) > logProbability(Label.NORMAL, t))
                .sorted(java.util.Comparator.comparingInt(String::length).reversed()).limit(5).toList();
        return new Prediction(evidence.isEmpty() ? Label.NORMAL : best, evidence);
    }

    static Label baseline(String clause) {
        if (NEGATED.matcher(clause).find()) return Label.NORMAL;
        if (REPAIR.matcher(clause).find()) return Label.REPAIR;
        if (DEFECT.matcher(clause).find()) return Label.DEFECT;
        return Label.NORMAL;
    }

    private boolean supportsRepair(String token) {
        return token.length() == 2 && frequencies.get(Label.REPAIR).containsKey(token)
                && logProbability(Label.REPAIR, token) > logProbability(Label.NORMAL, token)
                && logProbability(Label.REPAIR, token) > logProbability(Label.DEFECT, token);
    }

    private double logProbability(Label label, String token) {
        return Math.log((frequencies.get(label).getOrDefault(token, 0) + 1.0)
                / (totals.get(label) + vocabularySize));
    }

    private static List<String> tokens(String text) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.UnicodeScript.of(ch) != Character.UnicodeScript.HAN) continue;
            result.add(String.valueOf(ch));
            if (i + 1 < text.length() && Character.UnicodeScript.of(text.charAt(i + 1)) == Character.UnicodeScript.HAN) {
                result.add(text.substring(i, i + 2));
            }
        }
        return result;
    }
}
