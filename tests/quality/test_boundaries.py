import unittest
from scripts.quality.boundaries import BASE, IncompleteBuild, check, cycles


class BoundariesTest(unittest.TestCase):
    def test_sealed_or_internal_types_cannot_hide_a_new_participant(self):
        edges = {("a.A", "a.B"), ("a.B", "a.A")}
        allowed = {("a.A", "a.B")}
        check(edges, allowed)
        with self.assertRaises(IncompleteBuild):
            check(edges | {("a.B", "a.C"), ("a.C", "a.A")}, allowed)
        with self.assertRaises(IncompleteBuild):
            check({("a.A", "a.B")}, allowed)

    def test_package_cycle_does_not_require_two_classes_to_call_each_other(self):
        edges = {("a.A", "b.B"), ("b.C", "a.D")}
        self.assertFalse(cycles(edges))
        with self.assertRaisesRegex(IncompleteBuild, "跨包"):
            check(edges, set())

    def test_forbidden_reverse_direction_fails_even_without_cycle(self):
        with self.assertRaisesRegex(IncompleteBuild, "反向"):
            check({(BASE + "service.Call", BASE + "operations.Storage")}, set())
