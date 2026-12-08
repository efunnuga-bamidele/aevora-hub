from aevora_shared import guardian
from aevora_hub.server import floor_args

IBAN_LIKE = "GB82WEST12345698765432"  # base64 alphabet, and looks like an IBAN to the floor


def test_put_file_base64_is_not_read_as_text():
    args = {"path": "notes/a.txt", "base64": IBAN_LIKE}
    assert guardian.looks_secret(IBAN_LIKE)
    assert guardian.decide("file_write", "assistant", args=floor_args("put_file", args),
                           tool="put_file") != guardian.BLOCK


def test_put_file_path_is_still_checked():
    args = {"path": IBAN_LIKE, "base64": "aGVsbG8="}
    assert guardian.decide("file_write", "assistant", args=floor_args("put_file", args),
                           tool="put_file") == guardian.BLOCK


def test_other_tools_keep_every_arg():
    args = {"node_id": 3, "text": IBAN_LIKE}
    assert floor_args("type_text", args) == args
