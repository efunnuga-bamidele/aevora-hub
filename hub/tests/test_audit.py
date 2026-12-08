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


def test_head_names_the_last_row(tmp_path):
    audit = Audit(tmp_path)
    audit.log("kill", status="off")
    audit.log("kill", status="on")
    row = audit.db.execute("SELECT id, hash FROM audit ORDER BY id DESC LIMIT 1").fetchone()
    assert audit.read_head() == (row[0], row[1])
    assert (tmp_path / "audit_head").stat().st_mode & 0o777 == 0o600


def test_deleted_last_row_detected(tmp_path):
    audit = Audit(tmp_path)
    for i in range(3):
        audit.log("tool_call", request_id=f"r{i}")
    assert audit.verify_chain()
    audit.db.execute("DELETE FROM audit WHERE id = 3")
    audit.db.commit()
    assert not audit.verify_chain()  # rows 1-2 still chain; only the head shows the loss


def test_deleted_head_file_detected(tmp_path):
    audit = Audit(tmp_path)
    audit.log("tool_call", request_id="r0")
    (tmp_path / "audit_head").unlink()
    assert not audit.verify_chain()


def test_empty_log_without_head_verifies(tmp_path):
    assert Audit(tmp_path).verify_chain()


def test_parallel_logs_from_threads_and_a_second_process_keep_the_chain(tmp_path):
    """The server's worker threads and the CLI (its own connection) append at once."""
    from concurrent.futures import ThreadPoolExecutor
    server, cli = Audit(tmp_path), Audit(tmp_path)
    with ThreadPoolExecutor(16) as pool:
        list(pool.map(lambda i: (server if i % 3 else cli).log("tool_call", reason=str(i)),
                      range(200)))
    assert len(server.recent(500)) == 200
    assert server.verify_chain() and cli.verify_chain()
    server.close()
    cli.close()
