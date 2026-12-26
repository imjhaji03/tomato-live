"""Phase 01 connectivity check only."""
import json
from urllib.request import urlopen

with urlopen("http://app:8080/actuator/health", timeout=5) as response:
    if response.status != 200 or json.load(response).get("status") != "UP":
        raise SystemExit("Application is unhealthy")
print("Tomato Live is reachable and healthy")
