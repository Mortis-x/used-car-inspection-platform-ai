package com.usedcar.platform.ai;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.usedcar.platform.audit.AuditLog;
import com.usedcar.platform.audit.AuditLogMapper;
import com.usedcar.platform.audit.AuditLogService;
import com.usedcar.platform.common.BizException;
import com.usedcar.platform.evidence.FullReportSnapshot;
import com.usedcar.platform.evidence.PublicVerifyService;
import com.usedcar.platform.inspection.InspectionItem;
import com.usedcar.platform.inspection.InspectionItemMapper;
import com.usedcar.platform.inspection.InspectionOrderMapper;
import com.usedcar.platform.report.InspectionReport;
import com.usedcar.platform.report.InspectionReportMapper;
import com.usedcar.platform.vehicle.Vehicle;
import com.usedcar.platform.vehicle.VehicleMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Service
public class AiAssessmentService {
    private static final String REVIEW = "AI_REVIEW";
    private static final String MODEL_VERSION = "inspection-assist-v1";

    public record Extraction(String type, String item, String excerpt, List<String> evidence) {}
    public record Review(String decision, String opinion, String reviewer, LocalDateTime reviewedAt, boolean stale) {}
    public record Result(String modelVersion, String assessmentId, List<Extraction> extractions,
                         ResidualPriceModel.Estimate estimate, List<ReportAnomalies.Finding> findings,
                         String integrity, Review review) {}
    private record Snapshot(Long reportId, String assessmentId, List<Extraction> extractions,
                            ResidualPriceModel.Estimate estimate, List<ReportAnomalies.Finding> findings,
                            String integrity) {}
    private record ReviewData(String assessmentId, String decision, String opinion) {}

    private final InspectionTextModel extractor = new InspectionTextModel();
    private final ResidualPriceModel prices;
    private final InspectionReportMapper reports;
    private final InspectionItemMapper items;
    private final InspectionOrderMapper orders;
    private final VehicleMapper vehicles;
    private final PublicVerifyService verify;
    private final AuditLogMapper audit;
    private final AuditLogService auditService;
    private final ObjectMapper json;

    public AiAssessmentService(InspectionReportMapper reports, InspectionItemMapper items, InspectionOrderMapper orders,
                               VehicleMapper vehicles, PublicVerifyService verify, AuditLogMapper audit,
                               AuditLogService auditService, ObjectMapper json,
                               @Value("${inspection.ai.price-dataset:}") String datasetPath) throws IOException {
        this.reports = reports;
        this.items = items;
        this.orders = orders;
        this.vehicles = vehicles;
        this.verify = verify;
        this.audit = audit;
        this.auditService = auditService;
        this.json = json;
        this.prices = new ResidualPriceModel(datasetPath.isBlank() ? ResidualPriceModel.demo()
                : ResidualPriceModel.load(Path.of(datasetPath)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result analyze(String reportNo) {
        Snapshot current = snapshot(reportNo);
        return new Result(MODEL_VERSION, current.assessmentId(), current.extractions(), current.estimate(),
                current.findings(), current.integrity(), latestReview(current));
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Review review(String reportNo, AiAssessmentController.ReviewRequest request) {
        Snapshot current = snapshot(reportNo);
        if (!current.assessmentId().equals(request.assessmentId())) {
            throw new BizException(409, "分析依据已变化，请刷新分析后再复核");
        }
        ReviewData data = new ReviewData(current.assessmentId(), request.decision(), request.opinion().strip());
        auditService.record(REVIEW, "REPORT", current.reportId(), encode(data));
        return latestReview(current);
    }

    private Snapshot snapshot(String reportNo) {
        InspectionReport report = reports.selectOne(Wrappers.<InspectionReport>lambdaQuery()
                .eq(InspectionReport::getReportNo, reportNo));
        if (report == null) throw new BizException(404, "报告不存在");

        Vehicle vehicle = vehicles.selectById(report.getVehicleId());
        var order = orders.selectById(report.getOrderId());
        boolean archived = "SUPERSEDED".equals(report.getStatus());
        boolean issued = archived || "ACTIVE".equals(report.getStatus());
        List<InspectionItem> rows;
        List<ReportAnomalies.Finding> additional = new ArrayList<>();
        if (archived) {
            rows = archivedRows(report, additional);
        } else {
            rows = items.selectList(Wrappers.<InspectionItem>lambdaQuery()
                    .eq(InspectionItem::getOrderId, report.getOrderId())
                    .orderByAsc(InspectionItem::getSort).orderByAsc(InspectionItem::getId));
        }

        // Existing verification also compares the fields of archived reports according to its version rules.
        var verification = issued ? verify.checkIntegrity(reportNo) : null;
        String integrity = issued ? (verification.valid() ? "PASS" : "FAIL") : "NOT_APPLICABLE";
        List<ReportAnomalies.Finding> findings = ReportAnomalies.detect(report, rows, verification);
        findings.addAll(additional);
        if (order == null) {
            findings.add(new ReportAnomalies.Finding("缺失", "检测单", "无法定位报告关联的检测单。"));
        }
        if (vehicle == null) {
            findings.add(new ReportAnomalies.Finding("缺失", "车辆档案", "无法定位报告关联的车辆。"));
        } else if (vehicle.getFirstRegDate() == null || vehicle.getMileage() == null
                || vehicle.getBrand() == null || vehicle.getBrand().isBlank()
                || vehicle.getModel() == null || vehicle.getModel().isBlank()) {
            findings.add(new ReportAnomalies.Finding("缺失", "车辆字段", "车型、首次登记日期或里程缺失。"));
        }

        List<Extraction> extractions = new ArrayList<>();
        for (InspectionItem item : rows) {
            String label = item.getItemCode() + " " + item.getItemName();
            if (item.getDefectLevel() != null && item.getDefectLevel() > 0 && item.getDefectLevel() <= 3) {
                extractions.add(new Extraction("缺陷", label, "检测师已标注", List.of("缺陷等级 " + item.getDefectLevel())));
            }
            extract(extractions, label, item.getRemark());
        }
        if (order != null && !archived) extract(extractions, "检测单备注", order.getRemark());

        LocalDate date = report.getIssuedAt() != null ? report.getIssuedAt().toLocalDate()
                : report.getCreatedAt() != null ? report.getCreatedAt().toLocalDate() : LocalDate.now();
        ResidualPriceModel.Estimate estimate = estimate(vehicle, date);
        // Include the source data used by the analysis, including text that did not lead to an extraction.
        var source = Arrays.asList(MODEL_VERSION, report, vehicle, rows,
                order == null || archived ? null : order.getRemark(), estimate, findings);
        String assessmentId = UUID.nameUUIDFromBytes(encode(source).getBytes(StandardCharsets.UTF_8)).toString();
        return new Snapshot(report.getId(), assessmentId, List.copyOf(extractions), estimate, findings, integrity);
    }

    private List<InspectionItem> archivedRows(InspectionReport report, List<ReportAnomalies.Finding> findings) {
        List<InspectionItem> rows;
        try {
            var snapshot = report.getCanonicalJson() == null ? null : FullReportSnapshot.read(report.getCanonicalJson());
            rows = snapshot != null && snapshot.path("items").isArray()
                    ? FullReportSnapshot.archivedItems(snapshot) : List.of();
        } catch (IllegalArgumentException | BizException ex) {
            rows = List.of();
        }
        if (rows.isEmpty()) {
            findings.add(new ReportAnomalies.Finding("资料不足", "归档检测明细", "旧版或异常快照缺少可分析的检测明细。"));
        }
        return rows;
    }

    private ResidualPriceModel.Estimate estimate(Vehicle vehicle, LocalDate date) {
        if (vehicle == null || vehicle.getFirstRegDate() == null || vehicle.getMileage() == null
                || vehicle.getMileage() < 0 || vehicle.getFirstRegDate().isAfter(date)
                || vehicle.getBrand() == null || vehicle.getBrand().isBlank()
                || vehicle.getModel() == null || vehicle.getModel().isBlank()) {
            return new ResidualPriceModel.Estimate(null, prices.source(), List.of(),
                    List.of("车型、首次登记日期或里程缺失或无效，无法计算残值。"));
        }
        var input = new ResidualPriceModel.Input(ResidualPriceModel.model(vehicle.getBrand(), vehicle.getModel()),
                ChronoUnit.DAYS.between(vehicle.getFirstRegDate(), date) / 365.2425,
                vehicle.getMileage(), ResidualPriceModel.region(vehicle.getPlateNo()));
        return prices.predict(input);
    }

    private void extract(List<Extraction> result, String item, String remark) {
        if (remark == null || remark.isBlank()) return;
        for (String part : remark.split("[，,。；;、！!？?\\r\\n]+|(?:但|不过)")) {
            String excerpt = part.strip();
            if (excerpt.isEmpty()) continue;
            var prediction = extractor.predict(excerpt);
            switch (prediction.label()) {
                case DEFECT -> result.add(new Extraction("缺陷", item, excerpt, prediction.evidence()));
                case REPAIR -> result.add(new Extraction("维修项", item, excerpt, prediction.evidence()));
                case NORMAL -> { }
            }
        }
    }

    private Review latestReview(Snapshot snapshot) {
        AuditLog log = audit.selectOne(Wrappers.<AuditLog>lambdaQuery()
                .eq(AuditLog::getAction, REVIEW)
                .eq(AuditLog::getBizType, "REPORT")
                .eq(AuditLog::getBizId, snapshot.reportId())
                .orderByDesc(AuditLog::getId).last("limit 1"));
        if (log == null) return null;
        try {
            ReviewData data = json.readValue(log.getDetail(), ReviewData.class);
            return new Review(data.decision(), data.opinion(), log.getUsername(), log.getCreatedAt(),
                    !snapshot.assessmentId().equals(data.assessmentId()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("AI 复核记录格式异常", e);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("AI 分析数据无法序列化", e);
        }
    }
}
