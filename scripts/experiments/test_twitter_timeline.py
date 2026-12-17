import unittest

from predicate import ROOT, read
from twitter_timeline import changes, observations


class TimelineAuditTest(unittest.TestCase):
    def load_case(self, case):
        plan = read(ROOT / f"benchmarks/twitter-timeline/{case}.json")
        events = read(ROOT / f"benchmarks/regression/timeline-{case}/history.json")["events"]
        edges, tweets = changes(plan["input"])
        capture = dict(db_type="H2", final_following=edges, final_tweets=tweets)
        return plan, events, capture

    def test_mixed_post_absent_from_both_committed_timelines(self):
        plan, events, capture = self.load_case("mixed")
        diff = observations(plan, events, capture, "mixed", "rr")
        self.assertEqual([105], diff["visible_in_neither"])
        self.assertEqual([103, 102, 101], diff["before"])
        self.assertEqual([103, 101], diff["after"])
        self.assertEqual([105, 103, 102, 101], diff["observed"])
        capture["db_type"] = "POSTGRES-SAVE"
        with self.assertRaises(ValueError):
            observations(plan, events, capture, "mixed", "rr")
        stable = read(ROOT / "benchmarks/regression/timeline-stable/history.json")["events"]
        self.assertTrue(observations(plan, stable, capture, "mixed", "rr")["matches_snapshot"])

    def test_membership_changed_without_any_tweet_change(self):
        plan, events, capture = self.load_case("silent")
        diff = observations(plan, events, capture, "silent", "rc")
        self.assertEqual(diff["first_tweets"], diff["observed"])
        self.assertFalse(diff["matches_snapshot"])

    def test_cached_author_list_is_not_a_second_database_read(self):
        plan, events, capture = self.load_case("frozen")
        diff = observations(plan, events, capture, "frozen", "rc")
        self.assertTrue(diff["matches_snapshot"])
        events[4]["bound"] = capture["final_following"]
        with self.assertRaises(ValueError):
            observations(plan, events, capture, "frozen", "rc")

    def test_validate_both_writes_and_tweet_bodies(self):
        plan, events, capture = self.load_case("mixed")
        events[2]["edgeChanges"] = 0
        with self.assertRaises(ValueError):
            observations(plan, events, capture, "mixed", "rc")
        events[2]["edgeChanges"] = 1
        events[4]["tweets"][0]["body"] = "changed"
        with self.assertRaises(ValueError):
            observations(plan, events, capture, "mixed", "rc")
