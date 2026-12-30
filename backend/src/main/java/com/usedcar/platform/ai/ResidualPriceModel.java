package com.usedcar.platform.ai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

final class ResidualPriceModel {
    private static final double PRICE_SCALE = 100_000;
    private static final int EPOCHS = 800;
    private static final double STEP = 0.2;
    private static final double RIDGE = 0.01;
    private static final Pattern REGION = Pattern.compile("[京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼]");
    private static final List<String> DEMO_MODELS = List.of("大众 朗逸", "丰田 卡罗拉", "本田 思域", "宝马 3系", "奔驰 C级");
    private static final List<String> DEMO_REGIONS = List.of("鄂", "浙", "粤", "沪", "川");

    record Input(String model, double age, int mileage, String region) {}
    record Example(Input input, long yuan) {}
    record Contribution(String feature, String value, long yuan) {}
    record Estimate(Long yuan, String source, List<Contribution> contributions, List<String> limitations) {}
    record Dataset(List<Example> train, List<Example> test, String source) {}

    private final List<String> models;
    private final List<String> regions;
    private final double[] weights;
    private final Dataset data;
    private final double averagePrice;

    ResidualPriceModel(Dataset data) {
        this.data = data;
        Set<String> modelSet = new TreeSet<>();
        Set<String> regionSet = new TreeSet<>();
        for (Example row : data.train()) {
            modelSet.add(row.input().model());
            regionSet.add(row.input().region());
        }
        models = List.copyOf(modelSet);
        regions = List.copyOf(regionSet);
        weights = new double[3 + models.size() + regions.size()];
        averagePrice = data.train().stream().mapToLong(Example::yuan).average().orElseThrow();
        weights[0] = averagePrice / PRICE_SCALE;
        List<double[]> features = data.train().stream().map(row -> features(row.input())).toList();
        for (int iteration = 0; iteration < EPOCHS; iteration++) {
            double[] gradient = new double[weights.length];
            for (int i = 0; i < features.size(); i++) {
                double[] x = features.get(i);
                double error = dot(x) - data.train().get(i).yuan() / PRICE_SCALE;
                for (int j = 0; j < weights.length; j++) gradient[j] += error * x[j];
            }
            for (int j = 0; j < weights.length; j++) {
                weights[j] -= STEP * (gradient[j] / features.size() + (j == 0 ? 0 : RIDGE * weights[j]));
            }
        }
    }

    Estimate predict(Input input) {
        List<String> limitations = new ArrayList<>();
        if (!models.contains(input.model())) limitations.add("训练集没有该车型，本次使用总体车型系数。");
        if (!regions.contains(input.region())) limitations.add("地区未知或训练集未覆盖，未应用地区调整。");
        double maxAge = data.train().stream().mapToDouble(r -> r.input().age()).max().orElse(0);
        int maxMiles = data.train().stream().mapToInt(r -> r.input().mileage()).max().orElse(0);
        if (input.age() > maxAge || input.mileage() > maxMiles) limitations.add("车龄或里程超出训练样本范围，外推误差可能较大。");
        double[] x = features(input);
        List<Contribution> factors = new ArrayList<>();
        factors.add(new Contribution("模型截距", "训练所得", Math.round(weights[0] * PRICE_SCALE)));
        factors.add(new Contribution("车龄", "%.2f 年".formatted(input.age()), Math.round(weights[1] * x[1] * PRICE_SCALE)));
        factors.add(new Contribution("里程", input.mileage() + " km", Math.round(weights[2] * x[2] * PRICE_SCALE)));
        factors.add(new Contribution("车型", input.model(), Math.round(factor(models, input.model(), 3))));
        factors.add(new Contribution("地区", input.region(), Math.round(factor(regions, input.region(), 3 + models.size()))));
        long raw = Math.round(dot(x) * PRICE_SCALE);
        if (raw < 0) {
            limitations.add("模型外推为负，显示值按 0 元截断。");
        }
        return new Estimate(Math.max(0, raw), data.source(), factors, limitations);
    }

    String source() { return data.source(); }

    double baseline(Input input) {
        // Recover a reference price from the training rows, then apply a fixed depreciation rule.
        var peers = data.train().stream().filter(row -> row.input().model().equals(input.model())).toList();
        var cohort = peers.isEmpty() ? data.train() : peers;
        double reference = cohort.stream().mapToDouble(row -> row.yuan()
                + row.input().age() * 3_000 + row.input().mileage() * 0.12).average().orElseThrow();
        return Math.max(0, reference - input.age() * 3_000 - input.mileage() * 0.12);
    }

    private double factor(List<String> categories, String category, int offset) {
        int index = categories.indexOf(category);
        return index < 0 ? 0 : weights[offset + index] * PRICE_SCALE;
    }

    private double dot(double[] features) {
        double sum = 0;
        for (int i = 0; i < weights.length; i++) sum += features[i] * weights[i];
        return sum;
    }

    private double[] features(Input input) {
        double[] values = new double[weights.length];
        values[0] = 1;
        values[1] = Math.min(input.age(), 30) / 10;
        values[2] = Math.min(input.mileage(), 300_000) / 100_000.0;
        int model = models.indexOf(input.model());
        int region = regions.indexOf(input.region());
        if (model >= 0) values[3 + model] = 1;
        if (region >= 0) values[3 + models.size() + region] = 1;
        return values;
    }

    static String model(String brand, String model) {
        return (brand.strip() + " " + model.strip()).replaceAll("\\s+", " ");
    }

    static String region(String plate) {
        if (plate == null || plate.isBlank()) return "未知";
        String prefix = plate.strip().substring(0, 1);
        return REGION.matcher(prefix).matches() ? prefix : "未知";
    }

    static Dataset demo() {
        return new Dataset(simulate(240, 202601), simulate(100, 202602), "课程模拟样本");
    }

    private static List<Example> simulate(int size, long seed) {
        Random random = new Random(seed);
        int[] startingPrices = {135_000, 145_000, 165_000, 305_000, 330_000};
        int[] regionalAdjustments = {-5_000, 6_000, 3_000, 9_000, -3_000};
        List<Example> rows = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            int model = random.nextInt(DEMO_MODELS.size());
            int region = random.nextInt(DEMO_REGIONS.size());
            double age = 1 + random.nextDouble() * 11;
            int mileage = 5_000 + random.nextInt(175_001);
            long price = Math.round(startingPrices[model] - 7_100 * age - 0.18 * mileage
                    + regionalAdjustments[region] + (random.nextDouble() - 0.5) * 16_000);
            rows.add(new Example(new Input(DEMO_MODELS.get(model), age, mileage, DEMO_REGIONS.get(region)), price));
        }
        return List.copyOf(rows);
    }

    static Dataset load(Path file) throws IOException {
        List<Example> train = new ArrayList<>();
        List<Example> test = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        List<String> lines = Files.readAllLines(file);
        if (lines.size() > 5_001 || lines.isEmpty()
                || !lines.getFirst().equals("partition\tvehicle_key\tbrand\tmodel\tage_years\tmileage_km\tregion\tprice_yuan")) {
            throw new IllegalArgumentException("残值样本 TSV 表头错误或超过 5000 条");
        }
        for (int i = 1; i < lines.size(); i++) {
            String[] fields = lines.get(i).split("\t", -1);
            if (fields.length != 8 || fields[1].isBlank() || !ids.add(fields[1].strip())
                    || fields[2].isBlank() || fields[3].isBlank()) {
                throw new IllegalArgumentException("残值样本第 " + (i + 1) + " 行字段无效或车辆标识重复");
            }
            double age = Double.parseDouble(fields[4]);
            int mileage = Integer.parseInt(fields[5]);
            long price = Long.parseLong(fields[7]);
            if (!Double.isFinite(age) || age < 0 || age > 30 || mileage < 0 || mileage > 300_000
                    || price <= 0 || price > 10_000_000 || !REGION.matcher(fields[6]).matches()) {
                throw new IllegalArgumentException("残值样本第 " + (i + 1) + " 行的车龄、里程、地区或价格超出范围");
            }
            var example = new Example(new Input(model(fields[2], fields[3]), age, mileage, fields[6]), price);
            switch (fields[0]) {
                case "train" -> train.add(example);
                case "test" -> test.add(example);
                default -> throw new IllegalArgumentException("残值样本分区须为 train 或 test");
            }
        }
        // 当前实现使用密集特征，限制类别数量以避免不必要的启动开销。
        if (train.size() < 20 || test.size() < 5 || train.stream().map(row -> row.input().model()).distinct().count() > 100) {
            throw new IllegalArgumentException("训练至少需要 20 条、测试至少 5 条，训练车型最多 100 种");
        }
        return new Dataset(List.copyOf(train), List.copyOf(test), "项目配置的成交样本");
    }
}
