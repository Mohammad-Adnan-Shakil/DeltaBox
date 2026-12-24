package com.deltabox.backend.dto;

import java.util.List;
import java.util.Map;

public class DriverIntelligenceResponse {

    private Long driverId;
    private double rfPrediction;
    private double xgbPrediction;
    private List<Map<String, Object>> topFeatures;
    private String predictedRange;
    private List<Map<String, Object>> probabilityDistribution;
    private Map<String, Double> performanceBreakdown;
    private Double intervalCoverage;

    // GETTERS

    public Long getDriverId() {
        return driverId;
    }

    public double getRfPrediction() {
        return rfPrediction;
    }

    public double getXgbPrediction() {
        return xgbPrediction;
    }

    public List<Map<String, Object>> getTopFeatures() {
        return topFeatures;
    }

    public String getPredictedRange() {
        return predictedRange;
    }

    public List<Map<String, Object>> getProbabilityDistribution() {
        return probabilityDistribution;
    }

    public Map<String, Double> getPerformanceBreakdown() {
        return performanceBreakdown;
    }

    public Double getIntervalCoverage() {
        return intervalCoverage;
    }

    // SETTERS

    public void setDriverId(Long driverId) {
        this.driverId = driverId;
    }

    public void setRfPrediction(double rfPrediction) {
        this.rfPrediction = rfPrediction;
    }

    public void setXgbPrediction(double xgbPrediction) {
        this.xgbPrediction = xgbPrediction;
    }

    public void setTopFeatures(List<Map<String, Object>> topFeatures) {
        this.topFeatures = topFeatures;
    }

    public void setPredictedRange(String predictedRange) {
        this.predictedRange = predictedRange;
    }

    public void setProbabilityDistribution(List<Map<String, Object>> probabilityDistribution) {
        this.probabilityDistribution = probabilityDistribution;
    }

    public void setPerformanceBreakdown(Map<String, Double> performanceBreakdown) {
        this.performanceBreakdown = performanceBreakdown;
    }

    public void setIntervalCoverage(Double intervalCoverage) {
        this.intervalCoverage = intervalCoverage;
    }
}
