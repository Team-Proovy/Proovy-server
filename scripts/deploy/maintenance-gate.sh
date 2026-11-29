# Sourced by the deploy workflow after checkout.
check_scheduler_paused() {
  local allow_missing="$1" error_file response error
  local seen_scheduler="${RUNNER_TEMP}/maintenance-scheduler-observed"
  error_file="$(mktemp)" || return 1
  if response="$(gcloud scheduler jobs describe "$MAINTENANCE_SCHEDULER_JOB_NAME" \
    --location="$GCP_REGION" --project="$DEPLOY_PROJECT" --format=json 2>"$error_file")"; then
    rm -f "$error_file"
    # Once observed, even initial installs require this Scheduler to remain present.
    touch "$seen_scheduler" || return 1
    python3 scripts/deploy/verify-cloud-run.py paused "$response"
    return $?
  fi

  error="$(<"$error_file")"
  rm -f "$error_file"
  if [[ "$allow_missing" == true && ! -e "$seen_scheduler" &&
    ( "$error" == *"NOT_FOUND"* || "$error" == *"status=[404]"* ) ]]; then
    return 0
  fi
  echo "::error::Cloud Scheduler pause check failed: ${error}" >&2
  return 1
}

check_maintenance_drained() {
  local job executions
  local history_args=()
  check_scheduler_paused "$1" || return 1
  job="$(gcloud run jobs describe "$MAINTENANCE_JOB_NAME" \
    --region="$GCP_REGION" --project="$DEPLOY_PROJECT" --format=json)" || return 1
  executions="$(gcloud run jobs executions list --job="$MAINTENANCE_JOB_NAME" \
    --region="$GCP_REGION" --project="$DEPLOY_PROJECT" --format=json)" || return 1
  if [[ ! -e "${RUNNER_TEMP}/maintenance-scheduler-observed" ]]; then
    history_args=(require-empty-history)
  fi
  python3 scripts/deploy/verify-cloud-run.py drained "$job" "$executions" "${history_args[@]}" &&
    python3 scripts/deploy/verify-cloud-run.py local-secrets "$job"
}
