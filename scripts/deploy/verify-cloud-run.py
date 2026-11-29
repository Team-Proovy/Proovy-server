"""Fail-closed checks for the v1 Cloud Run resources used during deploy."""

import json
import re
import sys


def terminal(status):
    timestamp = status.get("completionTime")
    running = status.get("runningCount", 0)
    completed = [
        c for c in status.get("conditions", []) if c.get("type") == "Completed"
    ]
    return (
        type(running) is int
        and running == 0
        and isinstance(timestamp, str)
        and bool(timestamp.strip())
        and len(completed) == 1
        and completed[0].get("status") in ("True", "False")
    )


def drained(job, executions, *, require_empty_history=False):
    status = job["status"]
    latest = status.get("latestCreatedExecution", {})
    if not isinstance(latest, dict) or not isinstance(executions, list):
        raise TypeError("Invalid Job status or execution list")
    if require_empty_history:
        count = status.get("executionCount", 0)
        if type(count) is not int or count != 0 or latest or executions:
            raise ValueError("Missing Scheduler requires empty Job execution history")
    if latest:
        timestamp = latest.get("completionTimestamp")
        if (
            not latest.get("name")
            or not isinstance(timestamp, str)
            or not timestamp.strip()
            or latest.get("completionStatus")
            not in ("EXECUTION_SUCCEEDED", "EXECUTION_FAILED", "EXECUTION_CANCELLED")
        ):
            raise ValueError(
                "Active or undrained Job execution in latestCreatedExecution"
            )
    for execution in executions:
        if not terminal(execution["status"]):
            raise ValueError(
                f"Active or undrained Job execution: {execution['metadata']['name']}"
            )
        if latest and execution["metadata"]["name"] == latest["name"]:
            completed = next(
                c for c in execution["status"]["conditions"] if c["type"] == "Completed"
            )
            if (completed["status"] == "True") != (
                latest["completionStatus"] == "EXECUTION_SUCCEEDED"
            ):
                raise ValueError("Conflicting Job and execution completion status")


def supported_job_template(job):
    template = job["spec"]["template"]
    annotations = template.get("metadata", {}).get("annotations", {})
    if "run.googleapis.com/secrets" in annotations:
        raise ValueError("Maintenance Job Secret aliases are unsupported")
    task = template["spec"]["template"]["spec"]
    (container,) = task["containers"]
    overrides = [
        field
        for config, fields in (
            (task, ("volumes",)),
            (container, ("command", "args", "volumeMounts", "envFrom")),
        )
        for field in fields
        if config.get(field) not in (None, [])
    ]
    if container.get("workingDir") not in (None, ""):
        overrides.append("workingDir")
    if overrides:
        raise ValueError(
            f"Unsupported Maintenance Job template fields: {', '.join(overrides)}"
        )
    for entry in container.get("env", []):
        if "valueFrom" in entry:
            name = entry["valueFrom"]["secretKeyRef"]["name"]
            if not re.fullmatch(r"[A-Za-z0-9_-]{1,255}", name):
                raise ValueError(
                    "Maintenance Job Secret references must use local names"
                )


def job_config(job, origin, *, require_brain):
    if not re.fullmatch(r"https://[A-Za-z0-9.-]+", origin):
        raise ValueError("Expected a canonical HTTPS Brain origin")
    expected = {
        "BRAIN_BASE_URL": origin,
        "BRAIN_AUTH_MODE": "id-token",
        "BRAIN_ID_TOKEN_AUDIENCE": origin,
    }
    (container,) = job["spec"]["template"]["spec"]["template"]["spec"]["containers"]
    env = container.get("env", [])
    secret_entries = [entry for entry in env if "valueFrom" in entry]
    skeleton = container.get("image") == "us-docker.pkg.dev/cloudrun/container/hello"
    if secret_entries or not skeleton:
        db_secrets = {
            f"DB_{key}": f"db-{key.lower()}"
            for key in ("HOST", "PORT", "NAME", "USERNAME", "PASSWORD")
        }
        references = {
            entry["name"]: entry["valueFrom"]["secretKeyRef"]["name"]
            for entry in secret_entries
        }
        if len(secret_entries) != len(db_secrets) or references != db_secrets:
            raise ValueError("Maintenance Job must reference only its five DB Secrets")
    entries = [entry for entry in env if entry.get("name") in expected]
    if not entries and not require_brain:
        return
    if (
        len(entries) != len(expected)
        or any("valueFrom" in entry for entry in entries)
        or {entry["name"]: entry.get("value") for entry in entries} != expected
    ):
        raise ValueError(
            "Maintenance Job Brain configuration must match the canonical ID-token origin"
        )


def converged(service, revision):
    def routes_to(traffic, *, desired):
        if not isinstance(traffic, list) or not traffic:
            return False
        if any(
            t.get("tag")
            or (desired and t.get("latestRevision", False) is not False)
            or type(t.get("percent", 0)) is not int
            or t.get("percent", 0) < 0
            for t in traffic
        ):
            return False
        positive = [t for t in traffic if t.get("percent", 0) > 0]
        return (
            len(positive) == 1
            and positive[0].get("revisionName") == revision
            and positive[0]["percent"] == 100
        )

    generation = service["metadata"]["generation"]
    status = service["status"]
    ready = [c for c in status.get("conditions", []) if c.get("type") == "Ready"]
    if (
        generation is None
        or status.get("observedGeneration") != generation
        or len(ready) != 1
        or ready[0].get("status") != "True"
        or not routes_to(service["spec"]["traffic"], desired=True)
        or not routes_to(status["traffic"], desired=False)
    ):
        raise ValueError(f"Cloud Run routing is not converged on {revision}=100")


if __name__ == "__main__":
    try:
        operation, raw, *args = sys.argv[1:]
        if operation == "drained":
            drained(
                json.loads(raw),
                json.loads(args[0]),
                require_empty_history=args[1:] == ["require-empty-history"],
            )
        elif operation == "job-template":
            supported_job_template(json.loads(raw))
        elif operation == "job-config":
            job_config(
                json.loads(raw), args[0], require_brain=args[1:] == ["require-brain"]
            )
        elif operation == "converged":
            converged(json.loads(raw), args[0])
        elif operation == "paused":
            if json.loads(raw)["state"] != "PAUSED":
                raise ValueError("Cloud Scheduler must be PAUSED")
        else:
            raise ValueError(f"Unknown verification: {operation}")
    except (ValueError, TypeError, KeyError, AttributeError) as exc:
        sys.exit(f"Cloud Run deploy verification failed: {exc}")
