"""Offline tests for the splitter and its JSON Lines protocol."""
import json
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

import worker

HERE = Path(__file__).resolve().parent
SAMPLE = "甲😀乙\n\n尾段"
SHORT = [{"start": 0, "end": 4}, {"start": 6, "end": 8}]
LONG = [{"start": 0, "end": 8}]


class LibraryReferenceTest(unittest.TestCase):
    def test_library_reports_code_points_before_conversion(self):
        from semantic_text_splitter import TextSplitter

        self.assertEqual([(0, "甲😀乙"), (5, "尾段")],
                         TextSplitter(3, overlap=0).chunk_indices(SAMPLE))
        self.assertEqual([(0, SAMPLE)], TextSplitter(768, overlap=0).chunk_indices(SAMPLE))


class WorkerTest(unittest.TestCase):
    def test_utf16_offsets(self):
        self.assertEqual(SHORT, worker.split_text(SAMPLE, 3, 0))
        self.assertEqual(LONG, worker.split_text(SAMPLE, 768, 0))

    def test_trimmed_whitespace_counts_toward_offsets(self):
        text = " \t甲😀乙\r\n\r\n尾段  "
        self.assertEqual([{"start": 2, "end": 6}, {"start": 10, "end": 12}],
                         worker.split_text(text, 3, 0))

    def test_repeated_text(self):
        spans = worker.split_text("甲😀乙\n\n甲😀乙", 3, 0)
        self.assertEqual([{"start": 0, "end": 4}, {"start": 6, "end": 10}], spans)

    def test_blank_text(self):
        for text in ("", "  \n\t", "\r\n\u3000"):
            with self.subTest(text=text):
                self.assertEqual([], worker.split_text(text, 768, 0))

    def test_invalid_capacity_and_overlap(self):
        for size, overlap in ((0, 0), (-1, 0), (768, -1), (768, 1), (3, 3),
                              (True, 0), (768, False), (3.5, 0), ("768", 0)):
            with self.subTest(size=size, overlap=overlap):
                response = worker.handle(
                    dict(id="bad", text=SAMPLE, capacity=size, overlap=overlap))
                self.assertEqual("bad", response["id"])
                self.assertEqual("INVALID_ARGUMENT", response["error"])
                self.assertNotIn("spans", response)

    def test_invalid_envelope_and_missing_fields(self):
        valid = dict(id="ok", text=SAMPLE, capacity=768, overlap=0)
        for payload in (None, [], {}, dict(valid, id=" "), dict(valid, id=True)):
            with self.subTest(payload=payload):
                self.assertEqual({"id": None, "error": "INVALID_ARGUMENT"}, worker.handle(payload))
        for payload in (dict(valid, text=None), {"id": 42, "text": SAMPLE}):
            self.assertEqual({"id": payload["id"], "error": "INVALID_ARGUMENT"}, worker.handle(payload))

    def test_never_publishes_partial_or_inconsistent_ranges(self):
        request = dict(id=42, text="abc", capacity=3, overlap=0)
        for chunks in ([(0, "ab")], [(0, "ab"), (1, "bc")], [(0, "a"), (2, "c")], [(0, "xyz")]):
            with self.subTest(chunks=chunks), patch.object(worker, "TextSplitter") as splitter:
                splitter.return_value.chunk_indices.return_value = chunks
                self.assertEqual({"id": 42, "error": "SPLIT_FAILED"}, worker.handle(request))

    def test_long_section_preserves_every_nonblank_character_once(self):
        for text in ("字" * 769, "📖" * 768 + "终", ("甲😀乙。\n\nYes!  " * 230).strip()):
            with self.subTest(length=len(text)):
                spans = worker.split_text(text, 768, 0)
                raw = text.encode("utf-16-le")
                end = 0
                for item in spans:
                    start, stop = 2 * item["start"], 2 * item["end"]
                    self.assertLessEqual(end, start)
                    self.assertLess(start, stop)
                    self.assertLessEqual(stop, len(raw))
                    self.assertFalse(raw[end:start].decode("utf-16-le").strip())
                    piece = raw[start:stop].decode("utf-16-le")
                    self.assertTrue(piece.strip())
                    self.assertLessEqual(len(piece), 768)
                    end = stop
                self.assertFalse(raw[end:].decode("utf-16-le").strip())

    def test_two_requests_one_process(self):
        requests = [dict(id="t1", capacity=3, overlap=0, text=SAMPLE),
                    dict(id="bad", capacity=0, overlap=0, text="private-test-marker"),
                    dict(id="t2", capacity=768, overlap=0, text=SAMPLE)]
        payload = "".join(json.dumps(q, ensure_ascii=False) + "\n" for q in requests)
        result = subprocess.run([sys.executable, "-X", "utf8", "-u", str(HERE / "worker.py")],
                                input=payload, capture_output=True, encoding="utf-8",
                                timeout=10, check=True)
        self.assertNotIn("private-test-marker", result.stderr + result.stdout)
        lines = [json.loads(line) for line in result.stdout.splitlines()]
        self.assertEqual(3, len(lines))
        self.assertEqual({"id": "t1", "spans": SHORT}, lines[0])
        self.assertEqual("bad", lines[1]["id"])
        self.assertTrue(lines[1]["error"])
        self.assertNotIn("spans", lines[1])
        self.assertEqual({"id": "t2", "spans": LONG}, lines[2])

    def test_bad_input_lines_do_not_break_the_next_request(self):
        valid = dict(id="章节-一", text=SAMPLE, capacity=3, overlap=0)
        payload = b'{"text":"private-test-marker"\n\xff\n' + json.dumps(
            valid, ensure_ascii=False).encode("utf-8") + b"\n"
        result = subprocess.run([sys.executable, "-B", str(HERE / "worker.py")],
                                input=payload, capture_output=True, timeout=10, check=True)
        self.assertEqual(b"", result.stderr)
        self.assertEqual([{"id": None, "error": "INVALID_JSON"},
                          {"id": None, "error": "INVALID_JSON"},
                          {"id": "章节-一", "spans": SHORT}],
                         [json.loads(line) for line in result.stdout.splitlines()])


if __name__ == "__main__":
    unittest.main()
