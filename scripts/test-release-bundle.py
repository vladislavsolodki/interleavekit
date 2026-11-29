"""Exercise release bundle provenance, reproducibility, and contents."""

import hashlib
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase, main
from unittest.mock import patch
from zipfile import ZipFile


SPEC = spec_from_file_location("release_bundle", Path(__file__).with_name("release-bundle.py"))
RELEASE = module_from_spec(SPEC)
SPEC.loader.exec_module(RELEASE)
REVISION = "a" * 40
FINGERPRINT = "b" * 40
VERSION = "1.0.0"


class ReleaseBundleTest(TestCase):
    """Verify release safeguards without a real commit or signing key."""

    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.git = self.enterContext(patch.object(RELEASE.subprocess, "check_output"))
        self.git.side_effect = [f"{REVISION}\n{REVISION}\n", "", b"source export"]
        self.build = self.enterContext(patch.object(RELEASE, "build"))
        self.build.side_effect = self.stage_publication
        self.sign = self.enterContext(patch.object(RELEASE, "sign"))
        self.sign.side_effect = self.stage_signature

    def stage_publication(self, source, directory):
        """Stage identical fixture files for the three release modules."""
        self.assertEqual(source, b"source export")
        for name in ("core", "jdbc", "kafka"):
            artifact = f"interleavekit-{name}"
            version = directory / "io/github/vladislavsolodki" / artifact / VERSION
            version.mkdir(parents=True)
            for suffix in (".pom", ".module", ".jar", "-sources.jar", "-javadoc.jar"):
                payload = version / f"{artifact}-{VERSION}{suffix}"
                payload.write_text(payload.name, encoding="ascii")
        return directory

    def stage_signature(self, artifact, fingerprint):
        """Record each request for a detached signature under the selected key."""
        self.assertEqual(fingerprint, FINGERPRINT)
        signature = artifact.with_name(artifact.name + ".asc")
        signature.write_bytes(b"fixture signature")
        return signature

    def test_rejects_commit_ahead_of_remote(self):
        self.git.side_effect = [f"{REVISION}\n{'c' * 40}\n"]
        with self.assertRaisesRegex(ValueError, "freshly fetched origin/main"):
            RELEASE.bundle(self.root, REVISION, FINGERPRINT)
        self.build.assert_not_called()
        self.sign.assert_not_called()

    def test_rejects_dirty_checkout(self):
        self.git.side_effect = [f"{REVISION}\n{REVISION}\n", "?? untracked\n"]
        with self.assertRaisesRegex(ValueError, "worktree must be clean"):
            RELEASE.bundle(self.root, REVISION, FINGERPRINT)
        self.build.assert_not_called()
        self.sign.assert_not_called()

    def test_rejects_unreproducible_artifacts_before_signing(self):
        def stage_different_second_build(source, directory):
            staged = self.stage_publication(source, directory)
            if directory.name == "second":
                next(staged.rglob("*.pom")).write_bytes(b"different bytes")
            return staged

        self.build.side_effect = stage_different_second_build
        with self.assertRaisesRegex(ValueError, "Publication is not reproducible"):
            RELEASE.bundle(self.root, REVISION, FINGERPRINT)
        self.sign.assert_not_called()
        self.assertFalse(list(self.root.rglob("*.zip")))

    def test_packages_all_reproducible_artifacts_with_signatures_and_checksums(self):
        RELEASE.bundle(self.root, REVISION, FINGERPRINT)
        self.assertEqual(self.build.call_count, 2)
        self.assertEqual(self.sign.call_count, 15)
        path = self.root / "build/release" / f"interleavekit-{VERSION}-{REVISION}.zip"
        with ZipFile(path) as archive:
            expected = set()
            for artifact in ("core", "jdbc", "kafka"):
                module = f"interleavekit-{artifact}"
                for suffix in (".pom", ".module", ".jar", "-sources.jar", "-javadoc.jar"):
                    filename = f"{module}-{VERSION}{suffix}"
                    name = f"io/github/vladislavsolodki/{module}/{VERSION}/{filename}"
                    data = archive.read(name)
                    self.assertEqual(data, filename.encode("ascii"))
                    self.assertEqual(archive.read(name + ".asc"), b"fixture signature")
                    expected.update((name, name + ".asc"))
                    for algorithm in ("md5", "sha1", "sha256", "sha512"):
                        checksum = hashlib.new(algorithm, data, usedforsecurity=False).hexdigest()
                        checksum_name = f"{name}.{algorithm}"
                        self.assertEqual(archive.read(checksum_name), (checksum + "\n").encode("ascii"))
                        expected.add(checksum_name)
            self.assertCountEqual(archive.namelist(), expected)


if __name__ == "__main__":
    main()
