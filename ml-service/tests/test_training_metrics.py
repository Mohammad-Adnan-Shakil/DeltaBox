import pandas as pd
import pytest

from training.train import podium_precision, spearman_per_race_mean


def _data():
    return pd.DataFrame(
        {
            "season_year": [2025] * 6,
            "race_date": pd.to_datetime(
                ["2025-01-01"] * 3 + ["2025-02-01"] * 3
            ),
            "target_finish_position": [1, 2, 3, 1, 2, 3],
        }
    )


def test_custom_metrics_for_hand_made_predictions():
    data = _data()
    predictions = [1.0, 2.0, 3.0, 3.0, 1.0, 2.0]

    assert spearman_per_race_mean(data, predictions) == pytest.approx(0.25)
    assert podium_precision(data, predictions) == pytest.approx(1.0)
