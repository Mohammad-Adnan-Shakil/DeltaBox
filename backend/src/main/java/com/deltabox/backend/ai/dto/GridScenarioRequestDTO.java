package com.deltabox.backend.ai.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public class GridScenarioRequestDTO {

    @NotNull
    private Long driverId;

    @NotNull
    private Long raceId;

    @NotEmpty
    @Size(max = 22)
    private List<@NotNull @Min(1) @Max(22) Integer> gridPositions;

    public Long getDriverId() {
        return driverId;
    }

    public void setDriverId(Long driverId) {
        this.driverId = driverId;
    }

    public Long getRaceId() {
        return raceId;
    }

    public void setRaceId(Long raceId) {
        this.raceId = raceId;
    }

    public List<Integer> getGridPositions() {
        return gridPositions;
    }

    public void setGridPositions(List<Integer> gridPositions) {
        this.gridPositions = gridPositions;
    }
}
