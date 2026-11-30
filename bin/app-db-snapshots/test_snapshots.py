import contextlib
import gzip
import hashlib
import io
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import snapshots


class SnapshotCacheTest(unittest.TestCase):
    def test_fetch_verify_and_reuse(self):
        sql = b"SELECT 1;"
        digest = hashlib.sha256(sql).hexdigest()
        name = "v65/h2.sql"
        with tempfile.TemporaryDirectory() as directory:
            cache = Path(directory)
            with patch.object(snapshots, "download", return_value=gzip.compress(b"wrong")):
                with self.assertRaisesRegex(ValueError, "checksum"):
                    snapshots.fetch(cache, name, digest)
            self.assertEqual(list(cache.rglob("*.sql")), [])
            with patch.object(snapshots, "download", return_value=gzip.compress(sql)) as download:
                path = snapshots.fetch(cache, name, digest)
                self.assertEqual(path.read_bytes(), sql)
                self.assertEqual(snapshots.fetch(cache, name, digest), path)
                download.assert_called_once()
                path.write_bytes(b"damaged")
                self.assertEqual(snapshots.fetch(cache, name, digest).read_bytes(), sql)
                self.assertEqual(download.call_count, 2)

    def test_signed_download_when_cdn_is_unavailable(self):
        key = snapshots.object_key("v65/h2.sql", "abc")
        with patch("subprocess.run", return_value=subprocess.CompletedProcess([], 22)), \
             patch("subprocess.check_output", return_value=b"compressed SQL") as aws:
            self.assertEqual(snapshots.download(key), b"compressed SQL")
            aws.assert_called_once_with(["aws", "s3", "cp",
                                         "s3://metabase-ci-infra/app-db-snapshots/v65/abc/h2.sql.gz",
                                         "-", "--only-show-errors"])


class SnapshotPublicationTest(unittest.TestCase):
    def test_manifest_is_only_returned_after_a_complete_upload(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "v65").mkdir()
            sql = b"SELECT 1;"
            (root / "v65/h2.sql").write_bytes(sql)
            (root / "v65/mysql.sql").write_bytes(sql)
            output = io.StringIO()
            with patch.object(snapshots, "upload") as upload, contextlib.redirect_stdout(output):
                upload.side_effect = [None, RuntimeError("S3 is unavailable")]
                with self.assertRaisesRegex(RuntimeError, "S3 is unavailable"):
                    snapshots.publish(root)
                self.assertEqual(output.getvalue(), "")
                upload.side_effect = None
                snapshots.publish(root)
                digest = hashlib.sha256(sql).hexdigest()
                self.assertEqual(output.getvalue(), f"{digest}  v65/h2.sql\n{digest}  v65/mysql.sql\n")

    def test_retry_verifies_an_existing_object(self):
        sql = b"SELECT 1;"
        exists = subprocess.CompletedProcess([], 1, stderr="(PreconditionFailed)")
        with tempfile.TemporaryDirectory() as directory, \
             patch("subprocess.run", return_value=exists) as put, \
             patch("subprocess.check_output", return_value=gzip.compress(sql)) as get:
            body = Path(directory) / "body.gz"
            digest = hashlib.sha256(sql).hexdigest()
            snapshots.upload("v65/h2.sql", digest, sql, body)
            self.assertEqual(put.call_args.args[0][-2:], ["--if-none-match", "*"])
            self.assertEqual(gzip.decompress(body.read_bytes()), sql)
            get.return_value = gzip.compress(b"wrong")
            with self.assertRaisesRegex(RuntimeError, "Could not publish"):
                snapshots.upload("v65/h2.sql", digest, sql, body)


if __name__ == "__main__":
    unittest.main()
