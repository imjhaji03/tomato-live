import http from 'k6/http';
import { check } from 'k6';

export const options = {
  vus: 1,
  iterations: 1,
  thresholds: { checks: ['rate==1'], http_req_failed: ['rate==0'] },
};

export default function () {
  const response = http.get('http://app:8080/actuator/health', { timeout: '5s' });
  check(response, {
    'HTTP 200': r => r.status === 200,
    'application healthy': r => r.json('status') === 'UP',
  });
}
