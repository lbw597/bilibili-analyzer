import pytest

import llm_sentiment
import main


@pytest.mark.parametrize("value", ["0", "-1", "nan", "inf", "oops"])
def test_positive_argument_parsers_reject_invalid_values(value):
    with pytest.raises(Exception):
        llm_sentiment._positive_int_arg(value)
    with pytest.raises(Exception):
        llm_sentiment._positive_float_arg(value)


def test_bounded_argument_parser_rejects_excessive_concurrency():
    with pytest.raises(Exception, match="不能超过"):
        llm_sentiment._bounded_int_arg(
            str(llm_sentiment.MAX_WORKERS + 1),
            maximum=llm_sentiment.MAX_WORKERS,
            name="workers",
        )


def test_annotation_options_are_validated_before_io(monkeypatch, tmp_path):
    monkeypatch.setattr(llm_sentiment, "REQUEST_TIMEOUT", 120)
    with pytest.raises(ValueError, match="workers"):
        llm_sentiment.annotate_run(
            str(tmp_path), "key", workers=0, batch_size=1,
        )
    with pytest.raises(ValueError, match="max_cost"):
        llm_sentiment.annotate_run(
            str(tmp_path), "key", max_cost=0, workers=1, batch_size=1,
        )


@pytest.mark.parametrize("argv", [["main.py", "--limit", "-1"],
                                   ["main.py", "--number", "-1"],
                                   ["main.py", "--aid", "0"]])
def test_main_rejects_invalid_nonnegative_or_positive_values(monkeypatch, argv):
    monkeypatch.setattr("sys.argv", argv)
    with pytest.raises(SystemExit):
        main.main()
