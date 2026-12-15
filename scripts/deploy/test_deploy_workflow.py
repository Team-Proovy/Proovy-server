"""Offline workflow behavior tests. Run with python3 scripts/deploy/test_deploy_workflow.py."""

import json
import os
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / ".github/workflows/deploy.yml").read_text()
EXPRESSION = re.compile(r"\$\{\{\s*(.*?)\s*\}\}")
PREFLIGHT = "Preflight zero-scale queue, Maintenance Job, and baseline state"
SYNC = "Update maintenance Cloud Run Job"
PROMOTE = "Promote Server revision to 100% traffic and verify routing"
ENV = {
    "GCP_REGION": "asia-northeast3",
    "SERVICE_NAME": "server",
    "MAINTENANCE_JOB_NAME": "maintenance",
    "MAINTENANCE_SCHEDULER_JOB_NAME": "schedule",
    "RUN_DISPATCH_QUEUE_NAME": "dispatch",
    "RUN_DISPATCH_QUEUE_MAX_DISPATCHES_PER_SECOND": "10",
    "RUN_DISPATCH_QUEUE_MAX_CONCURRENT_DISPATCHES": "4",
    "RUN_DISPATCH_QUEUE_MAX_ATTEMPTS": "60",
    "RUN_DISPATCH_QUEUE_MAX_RETRY_DURATION": "900s",
    "RUN_DISPATCH_QUEUE_MIN_BACKOFF": "5s",
    "RUN_DISPATCH_QUEUE_MAX_BACKOFF": "15s",
    "RUN_DISPATCH_QUEUE_MAX_DOUBLINGS": "2",
    "IMAGE": "registry/server",
    "PUSHED_DIGEST": "sha256:candidate",
}
PROJECT = "fixture-project"
BRAIN_ORIGIN = "https://fixture-private-brain.run.app"
ACCOUNT = f"server@{PROJECT}.iam.gserviceaccount.com"
QUEUE_PATH = f"projects/{PROJECT}/locations/{ENV['GCP_REGION']}/queues/dispatch"
SKELETON = "us-docker.pkg.dev/cloudrun/container/hello"
OLD_IMAGE = "registry/server@sha256:previous"
JOB_WRITES = "run jobs update"
TRAFFIC_WRITES = "run services update-traffic"
FLOOR_WRITES = "run services update"

GCLOUD = """#!/usr/bin/env python3
import json, os, sys
from pathlib import Path

args = sys.argv[1:]
key = ' '.join(args[:4] if args[:3] == ['run', 'jobs', 'executions'] else args[:3])
root = Path(os.environ['RUNNER_TEMP'])
log = root / 'calls'
prior = [json.loads(line)[0] for line in log.read_text().splitlines()]
with log.open('a') as fh:
    fh.write(json.dumps([key, args]) + '\\n')
replies = json.loads((root / 'replies').read_text())[key]
reply = replies[min(prior.count(key), len(replies) - 1)]
if isinstance(reply, str):
    sys.exit(reply)
print(json.dumps(reply))
"""


def service(
    spec="previous",
    observed="previous",
    *,
    generation=8,
    obs_gen=8,
    ready="True",
    floor=1,
):
    return {
        "metadata": {
            "generation": generation,
            "annotations": {
                "run.googleapis.com/minScale": str(floor),
                "run.googleapis.com/maxScale": "1",
            },
        },
        "spec": {"traffic": [{"revisionName": spec, "percent": 100}]},
        "status": {
            "traffic": [{"revisionName": observed, "percent": 100}],
            "observedGeneration": obs_gen,
            "conditions": [{"type": "Ready", "status": ready}],
        },
    }


def job(image=OLD_IMAGE, *, alias=None, brain_origin=None):
    plain = {
        "SPRING_PROFILES_ACTIVE": "prod,maintenance-job",
        "GCS_PROJECT_ID": PROJECT,
        "GCS_BUCKET": "fixture-assets",
        "REDIS_SSL_ENABLED": "false",
        "RUN_DISPATCH_MODE": "local-poll",
    }
    if brain_origin is not None:
        plain.update(
            BRAIN_BASE_URL=brain_origin,
            BRAIN_AUTH_MODE="id-token",
            BRAIN_ID_TOKEN_AUDIENCE=brain_origin,
        )
    env = [{"name": name, "value": value} for name, value in plain.items()]
    for name in ("HOST", "PORT", "NAME", "USERNAME", "PASSWORD"):
        env.append(
            {
                "name": f"DB_{name}",
                "valueFrom": {
                    "secretKeyRef": {"name": f"db-{name.lower()}", "key": "latest"},
                },
            }
        )
    template = {
        "spec": {
            "taskCount": 1,
            "parallelism": 1,
            "template": {
                "spec": {
                    "serviceAccountName": ACCOUNT,
                    "containers": [{"image": image, "env": env}],
                }
            },
        }
    }
    if alias:
        template["metadata"] = {
            "annotations": {"run.googleapis.com/secrets": f"db-host:{alias}"}
        }
    return {
        "metadata": {"name": "maintenance", "generation": 8},
        "spec": {"template": template},
        "status": {
            "observedGeneration": 8,
            "executionCount": 0,
            "conditions": [{"type": "Ready", "status": "True"}],
        },
    }


class DeployWorkflowTest(unittest.TestCase):
    def new_runner(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.log = self.tmp / "calls"
        self.log.touch()
        stub = self.tmp / "gcloud"
        stub.write_text(GCLOUD)
        stub.chmod(0o700)
        self.snapshot = self.tmp / "pre-maintenance-job.json"
        self.summary = self.tmp / "summary"

    def setUp(self):
        self.new_runner()
        self.replies = {
            "tasks queues describe": [
                {
                    "name": QUEUE_PATH,
                    "state": "RUNNING",
                    "rateLimits": {
                        "maxDispatchesPerSecond": 10,
                        "maxConcurrentDispatches": 4,
                    },
                    "retryConfig": {
                        "maxAttempts": 60,
                        "maxRetryDuration": "900s",
                        "minBackoff": "5s",
                        "maxBackoff": "15s",
                        "maxDoublings": 2,
                    },
                }
            ],
            "scheduler jobs describe": [{"state": "PAUSED"}],
            "run jobs describe": [job()],
            "run jobs executions list": [[]],
            "run services describe": [service()],
            "run revisions describe": [
                {
                    "metadata": {
                        "annotations": {
                            "autoscaling.knative.dev/minScale": "0",
                            "autoscaling.knative.dev/maxScale": "1",
                        }
                    }
                }
            ],
            JOB_WRITES: [{}],
            TRAFFIC_WRITES: [{}],
            FLOOR_WRITES: [{}],
        }
        self.snapshot.write_text(json.dumps(job()))
        self.expressions = {
            **{f"env.{key}": value for key, value in ENV.items()},
            **{
                f"steps.config.outputs.{key}": value
                for key, value in {
                    "run_dispatch_mode": "cloud-tasks",
                    "project_id": PROJECT,
                    "server_sa_email": ACCOUNT,
                    "cloud_tasks_run_queue_path": QUEUE_PATH,
                    "min_instances": "0",
                    "max_instances": "1",
                    "gcs_bucket": "fixture-assets",
                }.items()
            },
            "steps.urls.outputs.brain_url": BRAIN_ORIGIN,
            "steps.preflight.outputs.prev_job_generation": "8",
            "steps.preflight.outputs.prev_serving_rev": "previous",
            "steps.preflight.outputs.prev_service_min_scale": "1",
            "steps.preflight.outputs.job_initial_install": "false",
            "steps.candidate.outputs.rev_name": "candidate",
            "inputs.prev_job_schema_compatible": "true",
        }

    def run_step(self, name):
        step = WORKFLOW.split(f"      - name: {name}\n", 1)[1].split(
            "\n      - name:", 1
        )[0]
        block = re.search(
            r"^        run: \|\n((?: {10}[^\n]*\n|\n)+)", step, re.MULTILINE
        )[1]
        script = EXPRESSION.sub(
            lambda match: self.expressions[match[1]], textwrap.dedent(block)
        )
        (self.tmp / "replies").write_text(json.dumps(self.replies))
        return subprocess.run(
            ["bash", "-e", "-s"],
            input=script,
            cwd=ROOT,
            text=True,
            capture_output=True,
            check=False,
            env={
                **os.environ,
                **ENV,
                "PATH": f"{self.tmp}:{os.environ['PATH']}",
                "RUNNER_TEMP": str(self.tmp),
                "GITHUB_STEP_SUMMARY": str(self.summary),
                "GITHUB_OUTPUT": str(self.tmp / "outputs"),
            },
        )

    def calls(self, key):
        return [
            args
            for cmd, args in map(json.loads, self.log.read_text().splitlines())
            if cmd == key
        ]

    def assert_failed(self, result):
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)

    def test_all_workflow_shell_blocks_parse(self):
        blocks = re.findall(
            r"^        run: (?:\|\n((?: {10}[^\n]*\n|\n)+)|([^\n]+))",
            WORKFLOW,
            re.MULTILINE,
        )
        self.assertEqual(
            len(blocks), len(re.findall(r"^        run:", WORKFLOW, re.MULTILINE))
        )
        for multiline, single_line in blocks:
            block = multiline or single_line
            result = subprocess.run(
                ["bash", "-n"],
                input=EXPRESSION.sub("fixture", textwrap.dedent(block)),
                text=True,
                capture_output=True,
                check=False,
            )
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_status_ahead_of_spec_and_generation_never_lowers_floor(self):
        self.replies["run services describe"] = [
            service(observed="candidate", obs_gen=7)
        ]
        self.assert_failed(self.run_step(PROMOTE))
        self.assertEqual(len(self.calls(TRAFFIC_WRITES)), 1)
        self.assertFalse(self.calls(FLOOR_WRITES) or self.calls(JOB_WRITES))

    def test_post_floor_requires_ready_and_generation(self):
        candidate = service("candidate", "candidate")
        failures = (
            service("candidate", "candidate", obs_gen=7, floor=0),
            service("candidate", "candidate", ready="False", floor=0),
        )
        for post_floor in failures:
            with self.subTest(status=post_floor["status"]):
                self.log.write_text("")
                self.replies["run services describe"] = [candidate, post_floor]
                self.assert_failed(self.run_step(PROMOTE))
                self.assertEqual(len(self.calls(FLOOR_WRITES)), 1)
                self.assertFalse(self.calls(JOB_WRITES))

    def test_converged_promotion_and_floor_pass(self):
        self.replies["run services describe"] = [
            service("candidate", "candidate"),
            service("candidate", "candidate", floor=0),
        ]
        result = self.run_step(PROMOTE)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(self.calls(FLOOR_WRITES)), 1)

    def test_pre_promotion_drain_failure_reports_without_mutation(self):
        cases = {
            "old running": {
                "run jobs executions list": [
                    [
                        {"metadata": {"name": "old"}, "status": {"runningCount": 1}},
                        {
                            "metadata": {"name": "new"},
                            "status": {
                                "completionTime": "2026-11-29T00:00:00Z",
                                "conditions": [{"type": "Completed", "status": "True"}],
                            },
                        },
                    ]
                ]
            },
            "scheduler resumed": {"scheduler jobs describe": [{"state": "ENABLED"}]},
            "malformed scheduler status": {
                "scheduler jobs describe": [{"unexpected": "PAUSED"}]
            },
        }
        for label, replies in cases.items():
            with self.subTest(label=label):
                self.log.write_text("")
                self.summary.write_text("")
                self.replies.update(
                    {
                        "scheduler jobs describe": [{"state": "PAUSED"}],
                        "run jobs executions list": [[]],
                        **replies,
                    }
                )
                # An eligible snapshot and a lowered old floor would otherwise permit writes.
                self.replies["run services describe"] = [service(floor=0)]
                self.assert_failed(self.run_step(PROMOTE))
                self.assertFalse(
                    self.calls(JOB_WRITES)
                    or self.calls(TRAFFIC_WRITES)
                    or self.calls(FLOOR_WRITES)
                )
                self.assertIn(
                    "promotion_failure_observed_job", self.summary.read_text()
                )

    def test_contradictory_latest_status_stops_initial_job_write(self):
        current_job = job()
        current_job["status"]["latestCreatedExecution"] = {
            "name": "unlisted",
            "completionStatus": "EXECUTION_RUNNING",
        }
        self.replies["run jobs describe"] = [current_job]
        self.assert_failed(self.run_step(SYNC))
        self.assertFalse(self.calls(JOB_WRITES))

    def test_both_recovery_writes_recheck_scheduler_and_drain(self):
        for step, mutation in ((SYNC, JOB_WRITES), (PROMOTE, TRAFFIC_WRITES)):
            with self.subTest(step=step):
                self.log.write_text("")
                self.replies[JOB_WRITES] = [{}]
                self.replies[TRAFFIC_WRITES] = [{}]
                self.replies[mutation] = ["lost update response"]
                self.replies["run jobs executions list"] = [
                    [],
                    [{"metadata": {"name": "late"}, "status": {"runningCount": 1}}],
                ]
                self.assert_failed(self.run_step(step))
                self.assertEqual(len(self.calls(JOB_WRITES)), 1 if step == SYNC else 0)
                self.assertEqual(len(self.calls("scheduler jobs describe")), 2)
                self.assertEqual(len(self.calls("run jobs executions list")), 2)

    def test_floor_recovery_only_restores_min(self):
        self.replies[TRAFFIC_WRITES] = ["lost response"]
        self.replies["run services describe"] = [service(floor=0), service(floor=1)]
        self.assert_failed(self.run_step(PROMOTE))
        (update,) = self.calls(FLOOR_WRITES)
        self.assertEqual(update[-2:], ["--min", "1"])
        self.assertEqual(len(self.calls(JOB_WRITES)), 1)

    def test_missing_scheduler_requires_skeleton_and_empty_history(self):
        self.replies["scheduler jobs describe"] = ["NOT_FOUND"]
        self.assert_failed(self.run_step(PREFLIGHT))
        skeleton = job(SKELETON)
        self.replies["run jobs describe"] = [skeleton]
        skeleton["status"]["executionCount"] = 1
        self.assert_failed(self.run_step(PREFLIGHT))
        skeleton["status"]["executionCount"] = 0
        result = self.run_step(PREFLIGHT)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("job_initial_install=true", (self.tmp / "outputs").read_text())

    def test_initial_sync_can_resume_in_fresh_runner_after_lost_response(self):
        digest = "sha256:" + "a" * 64
        self.expressions["env.PUSHED_DIGEST"] = digest
        self.expressions["inputs.prev_job_schema_compatible"] = "false"
        skeleton = job(SKELETON)
        committed = job(f"{ENV['IMAGE']}@{digest}", brain_origin=BRAIN_ORIGIN)
        committed["metadata"]["labels"] = {"proovy-maintenance-bootstrap": "pending"}
        self.replies["run jobs describe"] = [skeleton, skeleton, committed]
        self.replies["scheduler jobs describe"] = ["NOT_FOUND"]
        self.replies[JOB_WRITES] = ["lost response after update"]

        preflight = self.run_step(PREFLIGHT)
        self.assertEqual(preflight.returncode, 0, preflight.stdout + preflight.stderr)
        self.assertIn("job_initial_install=true", (self.tmp / "outputs").read_text())
        self.expressions["steps.preflight.outputs.job_initial_install"] = "true"
        self.assert_failed(self.run_step(SYNC))
        (first_update,) = self.calls(JOB_WRITES)
        self.assertEqual(
            first_update[-2:],
            ["--update-labels", "proovy-maintenance-bootstrap=pending"],
        )

        self.new_runner()
        self.replies["run jobs describe"] = [committed]
        self.replies[JOB_WRITES] = [{}]
        preflight = self.run_step(PREFLIGHT)
        self.assertEqual(preflight.returncode, 0, preflight.stdout + preflight.stderr)
        self.assertIn("job_initial_install=true", (self.tmp / "outputs").read_text())
        sync = self.run_step(SYNC)
        self.assertEqual(sync.returncode, 0, sync.stdout + sync.stderr)
        self.replies["run services describe"] = [
            service("candidate", "candidate"),
            service("candidate", "candidate", floor=0),
        ]
        promotion = self.run_step(PROMOTE)
        self.assertEqual(promotion.returncode, 0, promotion.stdout + promotion.stderr)

        self.new_runner()
        committed["status"]["executionCount"] = 1
        self.assert_failed(self.run_step(PREFLIGHT))
        # A stale preflight result cannot allow a Job write after execution history appears.
        result = self.run_step(SYNC)
        self.assert_failed(result)
        self.assertIn(
            "Missing Scheduler requires empty Job execution history", result.stderr
        )
        self.assertFalse(self.calls(JOB_WRITES))

        self.new_runner()
        established = job(f"{ENV['IMAGE']}@{digest}", brain_origin=BRAIN_ORIGIN)
        established["status"]["executionCount"] = 1
        self.replies["scheduler jobs describe"] = [{"state": "PAUSED"}]
        self.replies["run jobs describe"] = [committed, committed, established]
        preflight = self.run_step(PREFLIGHT)
        self.assertEqual(preflight.returncode, 0, preflight.stdout + preflight.stderr)
        self.assertIn("job_initial_install=false", (self.tmp / "outputs").read_text())
        self.expressions["steps.preflight.outputs.job_initial_install"] = "false"
        sync = self.run_step(SYNC)
        self.assertEqual(sync.returncode, 0, sync.stdout + sync.stderr)
        (established_update,) = self.calls(JOB_WRITES)
        self.assertEqual(
            established_update[-2:], ["--remove-labels", "proovy-maintenance-bootstrap"]
        )

    def test_scheduler_seen_in_preflight_must_still_exist(self):
        self.replies["run jobs describe"] = [job(SKELETON)]
        self.replies["scheduler jobs describe"] = [{"state": "PAUSED"}, "NOT_FOUND"]
        result = self.run_step(PREFLIGHT)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.expressions["steps.preflight.outputs.job_initial_install"] = "true"
        self.assert_failed(self.run_step(SYNC))
        self.assertFalse(self.calls(JOB_WRITES))

    def test_job_sync_uses_canonical_brain_env_attached_sa_and_db_only_secrets(self):
        candidate = job(
            f"{ENV['IMAGE']}@{ENV['PUSHED_DIGEST']}", brain_origin=BRAIN_ORIGIN
        )
        task = candidate["spec"]["template"]["spec"]["template"]["spec"]
        task["volumes"] = []
        task["containers"][0].update(
            command=[], args=[], volumeMounts=[], envFrom=[], workingDir=""
        )
        self.replies["run jobs describe"] = [job(), candidate]

        sync = self.run_step(SYNC)
        self.assertEqual(sync.returncode, 0, sync.stdout + sync.stderr)
        (update,) = self.calls(JOB_WRITES)
        self.assertEqual(update[update.index("--service-account") + 1], ACCOUNT)
        plain_env = update[update.index("--set-env-vars") + 1]
        for expected in (
            f"BRAIN_BASE_URL={BRAIN_ORIGIN}",
            f"BRAIN_ID_TOKEN_AUDIENCE={BRAIN_ORIGIN}",
            "BRAIN_AUTH_MODE=id-token",
            "RUN_DISPATCH_MODE=local-poll",
        ):
            self.assertIn(expected, plain_env.split("|"))
        self.assertEqual(
            update[update.index("--set-secrets") + 1].split(","),
            [
                f"DB_{key}=db-{key.lower()}:latest"
                for key in ("HOST", "PORT", "NAME", "USERNAME", "PASSWORD")
            ],
        )

    def test_job_readback_incorrect_audience_restores_previous_plain_env(self):
        previous = job(brain_origin=BRAIN_ORIGIN)
        candidate = job(
            f"{ENV['IMAGE']}@{ENV['PUSHED_DIGEST']}", brain_origin=BRAIN_ORIGIN
        )
        env = candidate["spec"]["template"]["spec"]["template"]["spec"]["containers"][
            0
        ]["env"]
        for item in env:
            if item["name"] == "BRAIN_ID_TOKEN_AUDIENCE":
                item["value"] = "https://unmatched.run.app"
        self.snapshot.write_text(json.dumps(previous))
        self.replies["run jobs describe"] = [
            previous,
            candidate,
            candidate,
            candidate,
            previous,
        ]

        result = self.run_step(SYNC)
        self.assert_failed(result)
        self.assertIn("canonical ID-token origin", result.stderr)
        _, rollback = self.calls(JOB_WRITES)
        self.assertIn(
            f"BRAIN_ID_TOKEN_AUDIENCE={BRAIN_ORIGIN}",
            rollback[rollback.index("--set-env-vars") + 1].split("|"),
        )
        self.assertIn(
            "restored_and_verified_previous_template", self.summary.read_text()
        )

    def test_missing_brain_job_config_fails_but_legacy_snapshot_can_be_restored(self):
        previous = job()
        candidate = job(f"{ENV['IMAGE']}@{ENV['PUSHED_DIGEST']}")
        self.replies["run jobs describe"] = [
            previous,
            candidate,
            candidate,
            candidate,
            previous,
        ]

        result = self.run_step(SYNC)
        self.assert_failed(result)
        _, rollback = self.calls(JOB_WRITES)
        self.assertNotIn("BRAIN_", rollback[rollback.index("--set-env-vars") + 1])
        self.assertIn(
            "restored_and_verified_previous_template", self.summary.read_text()
        )

    def test_promotion_rollback_rejects_snapshot_with_a_different_brain_origin(self):
        self.snapshot.write_text(
            json.dumps(job(brain_origin="https://unmatched.run.app"))
        )
        self.replies[TRAFFIC_WRITES] = ["lost response"]

        result = self.run_step(PROMOTE)
        self.assert_failed(result)
        self.assertIn("canonical ID-token origin", result.stderr)
        self.assertFalse(self.calls(JOB_WRITES))

    def test_promotion_rollback_rejects_extra_secret_in_snapshot(self):
        previous = job(brain_origin=BRAIN_ORIGIN)
        env = previous["spec"]["template"]["spec"]["template"]["spec"]["containers"][0][
            "env"
        ]
        env.append(
            {
                "name": "EXTRA",
                "valueFrom": {
                    "secretKeyRef": {"name": "extra-secret", "key": "latest"}
                },
            }
        )
        self.snapshot.write_text(json.dumps(previous))
        self.replies[TRAFFIC_WRITES] = ["lost response"]

        result = self.run_step(PROMOTE)
        self.assert_failed(result)
        self.assertIn("only its five DB Secrets", result.stderr)
        self.assertFalse(self.calls(JOB_WRITES))

    def test_existing_job_with_launcher_override_is_rejected_before_writes(self):
        altered = job(brain_origin=BRAIN_ORIGIN)
        task = altered["spec"]["template"]["spec"]["template"]["spec"]
        task["containers"][0].update(command=["/bin/sh"], args=["-c", "exit 0"])
        self.replies["run jobs describe"] = [altered]

        for step in (PREFLIGHT, SYNC):
            with self.subTest(step=step):
                result = self.run_step(step)
                self.assert_failed(result)
                self.assertIn(
                    "Unsupported Maintenance Job template fields: command, args",
                    result.stderr,
                )
                self.assertFalse(self.calls(JOB_WRITES))

    def test_sync_readback_rejects_each_runtime_override_without_attempting_rollback(
        self,
    ):
        for field, value in (
            ("command", ["/bin/sh"]),
            ("args", ["--spring.main.web-application-type=servlet"]),
            ("volumes", [{"name": "override", "emptyDir": {}}]),
            ("volumeMounts", [{"name": "override", "mountPath": "/app"}]),
            ("workingDir", "/different-app"),
            ("envFrom", [{"configMapRef": {"name": "override"}}]),
        ):
            with self.subTest(field=field):
                self.new_runner()
                previous = job(brain_origin=BRAIN_ORIGIN)
                self.snapshot.write_text(json.dumps(previous))
                altered = job(
                    f"{ENV['IMAGE']}@{ENV['PUSHED_DIGEST']}", brain_origin=BRAIN_ORIGIN
                )
                task = altered["spec"]["template"]["spec"]["template"]["spec"]
                target = task if field == "volumes" else task["containers"][0]
                target[field] = value
                self.replies["run jobs describe"] = [
                    previous,
                    altered,
                    altered,
                    altered,
                ]

                result = self.run_step(SYNC)
                self.assert_failed(result)
                self.assertIn(
                    f"Unsupported Maintenance Job template fields: {field}",
                    result.stderr,
                )
                self.assertEqual(len(self.calls(JOB_WRITES)), 1)
                self.assertNotIn(
                    "restored_and_verified_previous_template", self.summary.read_text()
                )

    def test_both_rollbacks_reject_unsupported_snapshot_and_restored_template(self):
        for step in (SYNC, PROMOTE):
            for invalid_snapshot in (True, False):
                with self.subTest(step=step, invalid_snapshot=invalid_snapshot):
                    self.new_runner()
                    previous = job(brain_origin=BRAIN_ORIGIN)
                    altered = job(brain_origin=BRAIN_ORIGIN)
                    task = altered["spec"]["template"]["spec"]["template"]["spec"]
                    if invalid_snapshot:
                        task["containers"][0]["args"] = [
                            "--spring.main.web-application-type=servlet"
                        ]
                        self.snapshot.write_text(json.dumps(altered))
                    else:
                        task["volumes"] = [{"name": "override", "emptyDir": {}}]
                        self.snapshot.write_text(json.dumps(previous))
                    self.replies["run jobs describe"] = [
                        previous,
                        previous,
                        previous,
                        altered,
                    ]
                    self.replies[JOB_WRITES] = (
                        ["lost update response", {}] if step == SYNC else [{}]
                    )
                    self.replies[TRAFFIC_WRITES] = (
                        ["lost traffic response"] if step == PROMOTE else [{}]
                    )

                    result = self.run_step(step)
                    self.assert_failed(result)
                    field = "args" if invalid_snapshot else "volumes"
                    self.assertIn(
                        f"Unsupported Maintenance Job template fields: {field}",
                        result.stderr,
                    )
                    expected_writes = int(step == SYNC) + int(not invalid_snapshot)
                    self.assertEqual(len(self.calls(JOB_WRITES)), expected_writes)
                    self.assertNotIn(
                        "restored_and_verified_previous_template",
                        self.summary.read_text(),
                    )

    def test_preflight_rejects_remote_secret_alias(self):
        self.replies["run jobs describe"] = [job(alias="projects/123/secrets/remote")]
        result = self.run_step(PREFLIGHT)
        self.assert_failed(result)
        self.assertIn("Secret aliases", result.stderr)

    def test_both_rollbacks_reject_aliased_snapshot_and_readback(self):
        for step, mutation in ((SYNC, JOB_WRITES), (PROMOTE, TRAFFIC_WRITES)):
            for alias_in_snapshot in (True, False):
                with self.subTest(step=step, alias_in_snapshot=alias_in_snapshot):
                    self.log.write_text("")
                    self.summary.write_text("")
                    self.replies[JOB_WRITES] = [{}]
                    self.replies[TRAFFIC_WRITES] = [{}]
                    self.replies[mutation] = ["failed", {}]
                    snapshot = (
                        job(alias="projects/123/secrets/old")
                        if alias_in_snapshot
                        else job()
                    )
                    self.snapshot.write_text(json.dumps(snapshot))
                    self.replies["run jobs describe"] = [
                        job(),
                        job(),
                        job(),
                        job(alias="projects/456/secrets/new"),
                    ]
                    result = self.run_step(step)
                    self.assert_failed(result)
                    self.assertIn("Secret aliases", result.stderr)
                    initial_writes = 1 if step == SYNC else 0
                    self.assertEqual(
                        len(self.calls(JOB_WRITES)),
                        initial_writes + (not alias_in_snapshot),
                    )
                    self.assertNotIn(
                        "restored_and_verified_previous_template",
                        self.summary.read_text(),
                    )

    def test_scheduler_lost_after_floor_records_state_without_rollback(self):
        self.replies["scheduler jobs describe"] = [
            {"state": "PAUSED"},
            {"state": "ENABLED"},
        ]
        self.replies["run services describe"] = [
            service("candidate", "candidate"),
            service("candidate", "candidate", floor=0),
            service(floor=0),
        ]
        self.assert_failed(self.run_step(PROMOTE))
        self.assertEqual(len(self.calls(FLOOR_WRITES)), 1)
        self.assertFalse(self.calls(JOB_WRITES))
        self.assertIn("promotion_failure_observed_job", self.summary.read_text())


if __name__ == "__main__":
    unittest.main()
