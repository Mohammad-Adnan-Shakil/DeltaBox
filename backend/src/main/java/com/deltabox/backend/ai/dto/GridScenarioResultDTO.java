package com.deltabox.backend.ai.dto;

public class GridScenarioResultDTO {

    private int gridPosition;
    private double predictedPosition;
    private String predictedRange;

    public GridScenarioResultDTO() {
    }

    public GridScenarioResultDTO(int gridPosition, double predictedPosition, String predictedRange) {
        this.gridPosition = gridPosition;
        this.predictedPosition = predictedPosition;
        this.predictedRange = predictedRange;
    }

    public int getGridPosition() {
        return gridPosition;
    }

    public void setGridPosition(int gridPosition) {
        this.gridPosition = gridPosition;
    }

    public double getPredictedPosition() {
        return predictedPosition;
    }

    public void setPredictedPosition(double predictedPosition) {
        this.predictedPosition = predictedPosition;
    }

    public String getPredictedRange() {
        return predictedRange;
    }

    public void setPredictedRange(String predictedRange) {
        this.predictedRange = predictedRange;
    }
}
