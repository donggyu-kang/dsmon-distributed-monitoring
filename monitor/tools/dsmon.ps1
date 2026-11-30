# Run the DSMon experiment tools (Java, in a container) from the repository root on Windows:
#   .\monitor\tools\dsmon.ps1 experiments E1_cpu:5
#   .\monitor\tools\dsmon.ps1 chaos delay catalogue 300
# The container drives the local Docker engine through its socket, joins the "sockshop" network to reach the
# collector, and reads/writes results/ and report/ of this repository (mounted at /work).
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
docker run --rm -i `
  -v /var/run/docker.sock:/var/run/docker.sock `
  -v "${root}:/work" `
  --network sockshop --ip 172.30.0.220 `
  -e API=http://collector:8080 -e REP_START -e SHOTS -e SOAK_MIN -e INGEST_S `
  dsmon/tools:latest @args
