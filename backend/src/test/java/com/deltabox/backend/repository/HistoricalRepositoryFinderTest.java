package com.deltabox.backend.repository;

import com.deltabox.backend.model.HistoricalQualifying;
import com.deltabox.backend.model.HistoricalResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
class HistoricalRepositoryFinderTest {

    @Autowired
    private HistoricalQualifyingRepository qualifyingRepository;

    @Autowired
    private HistoricalResultRepository resultRepository;

    @Test
    void findsQualifyingAndResultByRaceAndDriver() {
        HistoricalQualifying qualifying = new HistoricalQualifying();
        qualifying.setRaceId(139L);
        qualifying.setDriverId(15L);
        qualifying.setPosition(3);
        HistoricalQualifying savedQualifying = qualifyingRepository.saveAndFlush(qualifying);

        HistoricalResult result = new HistoricalResult();
        result.setRaceId(139L);
        result.setDriverId(15L);
        result.setFinishPosition(2);
        HistoricalResult savedResult = resultRepository.saveAndFlush(result);

        assertThat(qualifyingRepository.findByRaceIdAndDriverId(139L, 15L))
                .contains(savedQualifying);
        assertThat(resultRepository.findByRaceIdAndDriverId(139L, 15L))
                .contains(savedResult);
    }
}
