import pytest
from backend.app.main import choose_window, score_window


def test_choose_window_prefers_hook_rich_segment():
    segments = [
        {"start": 0, "end": 30, "text": "आज मौसम बहुत अच्छा है और हम घूमने जा रहे हैं। " * 4},
        {"start": 40, "end": 70, "text": "लेकिन अचानक एक बड़ा राज खुला! आखिर सच क्या है? यह सबसे चौंकाने वाली बात है। " * 4},
    ]
    assert choose_window(segments, 90, 30, "hi") >= 30


def test_score_window_is_zero_without_speech():
    assert score_window([], 0, 30, "hi") == 0


def test_choose_window_rejects_too_short_video():
    with pytest.raises(ValueError):
        choose_window([], 10, 30, "hi")


def test_english_hook_scoring():
    segment = [{"start": 0, "end": 20, "text": "But suddenly the truth is shocking! Why did this happen? " * 3}]
    assert score_window(segment, 0, 20, "en") > score_window(
        [{"start": 0, "end": 20, "text": "The weather is fine and we are walking outside. " * 3}], 0, 20, "en"
    )
