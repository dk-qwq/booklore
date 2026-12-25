"""Split one EPUB body group per UTF-8 JSON line, returning Java UTF-16 ranges."""
import json
import sys

from semantic_text_splitter import TextSplitter


def utf16_len(text: str) -> int:
    return len(text.encode("utf-16-le")) // 2


def split_text(text: str, capacity: int, overlap: int) -> list[dict[str, int]]:
    if not isinstance(text, str) or type(capacity) is not int or capacity <= 0:
        raise ValueError("Expected text and a positive integer capacity")
    if type(overlap) is not int or overlap != 0:
        raise ValueError("Only zero overlap is supported")
    if not text.strip():
        return []

    chunks = TextSplitter(capacity=capacity, overlap=overlap).chunk_indices(text)
    spans = []
    previous_end = 0
    utf16_end = 0
    for start, chunk in chunks:
        end = start + len(chunk)
        gap = text[previous_end:start]
        if (start < previous_end or gap.strip() or not chunk or len(chunk) > capacity
                or text[start:end] != chunk):
            raise RuntimeError("Invalid splitter range")

        # The splitter trims whitespace. Count each gap and chunk once, including
        # any paragraph separators, without re-encoding a growing prefix.
        utf16_start = utf16_end + utf16_len(gap)
        utf16_end = utf16_start + utf16_len(chunk)
        spans.append({"start": utf16_start, "end": utf16_end})
        previous_end = end

    if text[previous_end:].strip():
        raise RuntimeError("Incomplete splitter output")
    return spans


def handle(request: dict) -> dict:
    request_id = request.get("id") if isinstance(request, dict) else None
    if not (type(request_id) is int or isinstance(request_id, str) and request_id.strip()):
        return {"id": None, "error": "INVALID_ARGUMENT"}

    try:
        spans = split_text(request["text"], request["capacity"], request["overlap"])
    except (KeyError, ValueError, OverflowError):
        return {"id": request_id, "error": "INVALID_ARGUMENT"}
    except Exception:
        # Never echo a library exception: its message could contain book text.
        return {"id": request_id, "error": "SPLIT_FAILED"}
    return {"id": request_id, "spans": spans}


def main() -> None:
    for line in sys.stdin.buffer:
        try:
            request = json.loads(line.decode("utf-8"))
        except (ValueError, RecursionError):
            response = {"id": None, "error": "INVALID_JSON"}
        else:
            response = handle(request)
        print(json.dumps(response, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    main()
