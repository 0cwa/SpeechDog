"""Reviewed historical upstream release pins; no network access during grading.

These are release commit identities read from SpeechDog's fork point.
Reachability proves an ancestor, not an exact later imported snapshot after
cherry-picks. Never treat a tag from the PR checkout or a newer non-ancestor
as historical evidence.
"""
import subprocess

# Verified historical upstream release commit in notune/android_transcribe_app (v1.0.0).
# Used only when no recorded `Upstream:` merge commit exists in the target history.
PINS = {
    "upstream": (
        ("v1.0.0", "2e1239814d187845d907996437c5879f6b594d86"),
    ),
}
# Intentionally empty for SpeechDog: commit c7472bd hand-copied v1.0.1 linearly
# between v1.0.0 and the recorded v1.0.1 ancestry join (5fab747). Keep v1.0.0
# only in PINS as "reachable_release" so pre-join histories never emit
# authoritative grades against a stale base.
FORK_BASES = {}
REPOSITORY = {"upstream": "notune/android_transcribe_app"}


def is_ancestor(fp, left, right):
    try:
        fp.git("merge-base", "--is-ancestor", left, right)
        return True
    except subprocess.CalledProcessError as e:
        if e.returncode == 1:
            return False
        # A reviewed pin may legitimately not exist in another repository.
        # Distinguish missing objects from an ordinary non-ancestor.
        try:
            fp.git("cat-file", "-e", left + "^{commit}")
        except subprocess.CalledProcessError:
            return False
        raise


def recover(fp, origin, kind, pins=None):
    """Select the uniquely maximal reachable release; incomparable pins are ambiguous."""
    candidates = [(tag, oid) for tag, oid in (PINS if pins is None else pins).get(kind, ())
                  if is_ancestor(fp, oid, origin)]
    maxima = [(tag, oid) for tag, oid in candidates
              if not any(other != oid and is_ancestor(fp, oid, other) for _, other in candidates)]
    if not maxima or len({oid for _, oid in maxima}) != 1:
        return None
    tag, oid = maxima[-1]
    source = "fork_base" if oid in FORK_BASES.get(kind, ()) else "reachable_release"
    return {"kind": kind, "repository": REPOSITORY[kind], "ref": tag, "upstream_parent": oid,
            "source": source}
