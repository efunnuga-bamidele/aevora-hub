import sqlite3

from aevora_hub.audit import COLUMNS, Audit


def test_chain_verifies_and_detects_an_edited_row(tmp_path):
    audit = Audit(tmp_path)
    for i in range(3):
        audit.log("tool_call", device="phone", request_id=f"r{i}", tool="tap", category="tap",
                  tier=3, preset="assistant", decision="ask_first", status="done")
    assert audit.verify_chain()
    audit.close()

    db = sqlite3.connect(tmp_path / "audit.db")
    db.execute("UPDATE audit SET status = 'denied' WHERE id = 2")
    db.commit()
    db.close()
    assert not Audit(tmp_path).verify_chain()


def test_deleted_middle_row_detected(tmp_path):
    audit = Audit(tmp_path)
    for i in range(3):
        audit.log("tool_call", request_id=f"r{i}")
    audit.db.execute("DELETE FROM audit WHERE id = 2")
    audit.db.commit()
    assert not audit.verify_chain()


def test_no_column_for_arguments_or_content():
    assert not {"args", "text", "result", "content"} & set(COLUMNS)
