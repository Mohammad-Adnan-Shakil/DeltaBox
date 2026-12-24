package com.deltabox.backend.ai.dto;

import java.util.List;
import java.util.Map;

public class PredictionResponseDTO {

    private double predictedPosition;
    private double rfPrediction;
    private double xgbPrediction;
    private boolean modelAgreement;
    private String predictedRange;
    private List<Map<String, Object>> topFeatures;
    private List<Map<String, Object>> probabilityDistribution;
    private Map<String, Double> performanceBreakdown;
    private boolean insufficientData;
    private Double intervalCoverage;

    public PredictionResponseDTO() {}

    public PredictionResponseDTO(double predictedPosition) {
        this.predictedPosition = predictedPosition;
    }

    public double getPredictedPosition() { return predictedPosition; }
    public void setPredictedPosition(double predictedPosition) { this.predictedPosition = predictedPosition; }

    public double getRfPrediction() { return rfPrediction; }
    public void setRfPrediction(double rfPrediction) { this.rfPrediction = rfPrediction; }

    public double getXgbPrediction() { return xgbPrediction; }
    public void setXgbPrediction(double xgbPrediction) { this.xgbPrediction = xgbPrediction; }

    public boolean isModelAgreement() { return modelAgreement; }
    public void setModelAgreement(boolean modelAgreement) { this.modelAgreement = modelAgreement; }

    public String getPredictedRange() { return predictedRange; }
    public void setPredictedRange(String predictedRange) { this.predictedRange = predictedRange; }

    public List<Map<String, Object>> getTopFeatures() { return topFeatures; }
    public void setTopFeatures(List<Map<String, Object>> topFeatures) { this.topFeatures = topFeatures; }

    public List<Map<String, Object>> getProbabilityDistribution() { return probabilityDistribution; }
    public void setProbabilityDistribution(List<Map<String, Object>> probabilityDistribution) { this.probabilityDistribution = probabilityDistribution; }

    public Map<String, Double> getPerformanceBreakdown() { return performanceBreakdown; }
    public void setPerformanceBreakdown(Map<String, Double> performanceBreakdown) { this.performanceBreakdown = performanceBreakdown; }

    public boolean isInsufficientData() { return insufficientData; }
    public void setInsufficientData(boolean insufficientData) { this.insufficientData = insufficientData; }

    public Double getIntervalCoverage() { return intervalCoverage; }
    public void setIntervalCoverage(Double intervalCoverage) { this.intervalCoverage = intervalCoverage; }
}
