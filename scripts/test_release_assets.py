"""Exercise release validation against synthetic artifacts and mocked GitHub calls."""

import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock


spec = importlib.util.spec_from_file_location("release_assets", Path(__file__).with_name("release-assets.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class ReleaseAssetsTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        event = self.directory / "event.json"
        event.write_text("{}", encoding="utf-8")
        self.artifacts = self.directory / "artifacts"
        self.artifacts.mkdir()
        self.environment = {
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_EVENT_PATH": str(event),
            "GITHUB_REF_TYPE": "tag",
            "GITHUB_REF_NAME": "v1.0.1",
            "GITHUB_REPOSITORY": release.REPOSITORY,
            "GITHUB_RUN_ID": "123",
            "MAVEN_VERIFICATION_RESULT": "success",
            "NATIVE_PACKAGING_RESULT": "success",
        }
        self.enterContext(mock.patch.dict(os.environ, self.environment))
        self.command = self.enterContext(mock.patch.object(release, "release_command"))

    def make_artifacts(self, tag):
        files = []
        for platform in release.PLATFORMS:
            directory = self.artifacts / f"daymark-{platform}"
            directory.mkdir()
            archive = directory / f"Daymark-{tag}-{platform}.zip"
            archive.write_bytes(f"synthetic bytes for {platform}".encode())
            checksum = archive.with_suffix(".zip.sha256")
            checksum.write_text(f"{release.sha256(archive)}  {archive.name}\n", encoding="ascii")
            files.extend((archive, checksum))
        return files

    def mock_publication(self, tag, prerelease):
        files = self.make_artifacts(tag)
        self.enterContext(mock.patch.object(release, "git", return_value="abc"))
        responses = {"git/ref/heads/main": {"object": {"sha": "abc"}}, "compare/abc...abc": {"status": "identical"}}
        self.enterContext(mock.patch.object(release, "api", side_effect=responses.__getitem__))
        self.require_tag = self.enterContext(mock.patch.object(release, "require_current_tag"))
        self.find_release = self.enterContext(mock.patch.object(release, "find_release"))
        self.uploaded_assets = self.enterContext(mock.patch.object(release, "uploaded_assets"))
        draft = {"draft": True, "prerelease": prerelease, "body": "<!-- Daymark Actions run 123 for abc -->"}
        self.find_release.side_effect = [None, draft]
        self.uploaded_assets.side_effect = [{}, dict.fromkeys(path.name for path in files)]
        return files, draft

    def test_version_metadata_matches_tag(self):
        self.assertEqual("v1.0.1", release.archive_version(release.release_tag(), "1.0.1"))
        for version in ("1.0.1-SNAPSHOT", "1.0.0"):
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "does not match"):
                release.archive_version(release.release_tag(), version)
        with mock.patch.dict(os.environ, GITHUB_REF_NAME="v1.0.0-rc.1"):
            self.assertEqual("v1.0.0-rc.1", release.archive_version(release.release_tag(), "1.0-SNAPSHOT"))

    def test_invalid_tags_are_rejected(self):
        for tag in ("1.0.1", "v1.0", "v01.0.1", "v1.0.1-rc.0", "v1.0.1-rc.01", "v1.0.1+build"):
            with self.subTest(tag=tag), mock.patch.dict(os.environ, GITHUB_REF_NAME=tag):
                with self.assertRaisesRegex(ValueError, "Release tags must have the form"):
                    release.release_tag()

    def test_unused_events_never_publish(self):
        for event in ("pull_request", "workflow_dispatch"):
            with self.subTest(event=event), mock.patch.dict(os.environ, GITHUB_EVENT_NAME=event):
                self.assertIsNone(release.release_tag())
                with self.assertRaisesRegex(ValueError, "Only a release tag push"):
                    release.publish(self.artifacts)
        Path(self.environment["GITHUB_EVENT_PATH"]).write_text(json.dumps({"deleted": True}), encoding="utf-8")
        self.assertIsNone(release.release_tag())
        self.command.assert_not_called()

    def test_failed_or_skipped_jobs_never_publish(self):
        for job in ("MAVEN_VERIFICATION_RESULT", "NATIVE_PACKAGING_RESULT"):
            for result in ("failure", "cancelled", "skipped", ""):
                with self.subTest(job=job, result=result), mock.patch.dict(os.environ, {job: result}):
                    with self.assertRaisesRegex(ValueError, "requires successful Maven verification and native packaging"):
                        release.publish(self.artifacts)
        self.command.assert_not_called()

    def test_missing_platform_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "Expected exactly three platform"):
            release.publish(self.artifacts)
        self.command.assert_not_called()

    def test_invalid_checksum_is_rejected(self):
        archive, *_ = self.make_artifacts("v1.0.1")
        archive.write_bytes(b"corrupted")
        with self.assertRaisesRegex(ValueError, "SHA-256 verification failed"):
            release.publish(self.artifacts)
        self.command.assert_not_called()

    def test_stable_release_is_published_as_latest(self):
        tag = "v1.0.1"
        self.mock_publication(tag, prerelease=False)
        release.publish(self.artifacts)
        create, upload, edit = self.command.call_args_list
        self.assertIn("--draft", create.args)
        self.assertIn("--latest=false", create.args)
        self.assertEqual(("upload", tag), upload.args[:2])
        self.assertNotIn("--clobber", upload.args)
        self.assertEqual(("edit", tag, "--verify-tag", "--draft=false", "--prerelease=false", "--latest"), edit.args)
        self.require_tag.assert_has_calls([mock.call(tag, "abc"), mock.call(tag, "abc")])

    def test_release_candidate_stays_out_of_latest(self):
        tag = "v1.0.1-rc.1"
        self.mock_publication(tag, prerelease=True)
        with mock.patch.dict(os.environ, GITHUB_REF_NAME=tag):
            release.publish(self.artifacts)
        create, _, edit = self.command.call_args_list
        self.assertIn("--prerelease=true", create.args)
        self.assertEqual(("edit", tag, "--verify-tag", "--draft=false", "--prerelease=true", "--latest=false"), edit.args)

    def test_existing_published_release_or_foreign_draft_is_rejected(self):
        _, draft = self.mock_publication("v1.0.1", prerelease=False)
        self.find_release.side_effect = None
        for conflict in ({**draft, "draft": False}, {**draft, "body": "Another workflow run"}):
            with self.subTest(conflict=conflict):
                self.find_release.return_value = conflict
                with self.assertRaisesRegex(ValueError, "outside this run's draft"):
                    release.publish(self.artifacts)
        self.command.assert_not_called()

    def test_new_draft_can_take_time_to_become_visible(self):
        _, draft = self.mock_publication("v1.0.1", prerelease=False)
        self.find_release.side_effect = [None, None, draft]
        with mock.patch.object(release.time, "sleep") as sleep:
            release.publish(self.artifacts)
        sleep.assert_called_once_with(1)
        self.assertEqual("edit", self.command.call_args.args[0])

    def test_failed_upload_leaves_draft_unpublished(self):
        _, draft = self.mock_publication("v1.0.1", prerelease=False)
        self.find_release.side_effect = [draft]
        self.command.side_effect = subprocess.CalledProcessError(1, "gh release upload")
        with self.assertRaises(subprocess.CalledProcessError):
            release.publish(self.artifacts)
        self.command.assert_called_once()
        self.assertEqual("upload", self.command.call_args.args[0])

    def test_incomplete_upload_leaves_draft_unpublished(self):
        self.mock_publication("v1.0.1", prerelease=False)
        self.uploaded_assets.side_effect = [{}, {}]
        with self.assertRaisesRegex(ValueError, "missing validated assets"):
            release.publish(self.artifacts)
        self.assertEqual(["create", "upload"], [call.args[0] for call in self.command.call_args_list])
