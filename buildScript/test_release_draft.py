import unittest

from release_draft import check_draft


class DraftCheckTest(unittest.TestCase):
    tag = "v0.3.6"
    sha = "a" * 40
    draft = dict(isDraft=True, tagName=tag, targetCommitish=sha)

    def test_exact_draft(self):
        check_draft(self.draft, self.tag, self.sha)

    def test_retarget_only_before_upload(self):
        old = dict(self.draft, targetCommitish="b" * 40)
        check_draft(old, self.tag)
        with self.assertRaises(ValueError):
            check_draft(old, self.tag, self.sha)

    def test_published_or_ambiguous_never_editable(self):
        for flag in (False, None, "true", 1):
            for commit in (None, self.sha):
                with self.subTest(flag=flag, commit=commit), self.assertRaises(ValueError):
                    check_draft(dict(self.draft, isDraft=flag), self.tag, commit)

    def test_missing_fields_or_wrong_tag(self):
        for data in (None, [], {}, {"isDraft": True}, dict(self.draft, tagName="v0.3.5")):
            with self.subTest(data=data), self.assertRaises(ValueError):
                check_draft(data, self.tag)

    def test_no_branch_short_sha_or_empty_target(self):
        for target in ("main", self.sha[:7], ""):
            with self.subTest(target=target), self.assertRaises(ValueError):
                check_draft(dict(self.draft, targetCommitish=target), self.tag, target)


if __name__ == "__main__":
    unittest.main()
