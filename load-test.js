
import http from 'k6/http';
import { check } from 'k6';

export const options = {
    vus: 1,
    iterations: 1,
};

export default function () {
    const response = http.get(
        'http://localhost:8080/api/test/me',
        {
            headers: {
                Authorization: `Bearer ${__ENV.CUSTOMER_TOKEN}`,
            },
        }
    );

    console.log('STATUS: ' + response.status);
    console.log('BODY: ' + response.body);

    check(response, {
        'authentication successful': (r) => r.status === 200,
    });
}
