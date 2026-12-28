// Debug testnet only. The host arms one signed unary RPC and reconnects after the journal is durable.
import http2 from 'node:http2';
import { createHash } from 'node:crypto';
import { createInterface } from 'node:readline';

const remote = new URL(process.argv[2]);
if (remote.protocol !== 'https:') throw new Error('Use a TLS testnet DAPI endpoint');
const broadcast = '/org.dash.platform.dapi.v0.Platform/broadcastStateTransition';
const server = http2.createServer();
const clients = new Set();
let upstream;
let mode;
let isolated = false;
let permitSecondBatch = false;
let firstDigest;
let forwarded = 0;
let waitingForContract = false;
let waitForHistory = false;

function peer() {
    if (!upstream || upstream.destroyed || upstream.closed) {
        upstream = http2.connect(remote);
        upstream.on('error', e => console.error('DAPI connection:', e.message));
    }
    return upstream;
}

function disconnect() {
    for (const client of clients) client.destroy();
}

server.on('sessionError', e => console.error('HTTP/2:', e.message));
server.on('session', client => {
    clients.add(client);
    client.on('error', () => {});
    client.on('close', () => clients.delete(client));
});
server.on('stream', (stream, headers) => {
    stream.on('error', () => {});
    if (isolated) return stream.session.destroy();
    const chunks = [];
    stream.on('data', chunk => chunks.push(chunk));
    stream.on('end', () => {
        if (isolated || stream.destroyed) return;
        // Leave only the pre-create contract RPC unanswered. With one endpoint the
        // SDK exhausts its addresses after the deadline. Reject any premature write.
        if (waitForHistory && headers[':path'].endsWith('/getDocuments')) {
            waitForHistory = false;
            waitingForContract = true;
            console.log('HISTORY requested');
        } else if (waitingForContract && headers[':path'].endsWith('/getDataContract')) {
            console.log('CUT contract-deadline');
            return;
        }
        const body = Buffer.concat(chunks);
        const isWrite = headers[':path'] === broadcast;
        const digest = isWrite ? createHash('sha256').update(body).digest('hex') : undefined;
        const fault = isWrite && mode;
        if (fault) {
            firstDigest = digest;
            permitSecondBatch = fault === 'accepted';
            mode = undefined;
            isolated = true;
            console.log('BROADCAST', fault, 'bytes=' + body.length, 'sha256=' + digest);
            if (fault === 'missing') {
                disconnect();
                console.log('CUT before-forward');
                return;
            }
        } else if (isWrite && (!permitSecondBatch || digest === firstDigest || forwarded >= 2)) {
            // An unexpected write invalidates the test; do not forward it.
            console.error('UNEXPECTED broadcast', digest);
            isolated = true;
            disconnect();
            return;
        }
        if (isWrite) forwarded++;
        const request = peer().request({ ...headers, ':scheme': 'https', ':authority': remote.host });
        let trailers = {};
        let status;
        let httpStatus;
        request.on('error', e => {
            console.error('upstream RPC:', headers[':path'], e.message);
            if (!stream.destroyed && !stream.closed) stream.close(http2.constants.NGHTTP2_INTERNAL_ERROR);
        });
        request.on('response', h => {
            status = h['grpc-status'];
            httpStatus = h[':status'];
            if (fault || isolated || stream.destroyed) return;
            stream.respond(h, { waitForTrailers: true });
            stream.on('wantTrailers', () => { if (!stream.destroyed) stream.sendTrailers(trailers); });
        });
        request.on('trailers', h => {
            trailers = h;
            status = h['grpc-status'];
        });
        request.on('data', chunk => {
            if (!fault && !isolated && !stream.destroyed) stream.write(chunk);
        });
        request.on('end', () => {
            if (isWrite) console.log('UPSTREAM', digest, 'http=' + httpStatus, 'grpc=' + status);
            if (!fault && !isolated && !stream.destroyed) stream.end();
        });
        request.end(body, () => {
            if (fault) {
                disconnect();
                console.log('CUT after-forward');
            }
        });
    });
});
createInterface({ input: process.stdin }).on('line', command => {
    if (command === 'preflight' && forwarded === 0) {
        // The wallet reads the contract for owner history first. Fail the next
        // contract read, inside DocumentTransactions.create, after that search.
        waitForHistory = true;
        console.log('ARMED preflight');
    } else if (command === 'history' && forwarded === 0) {
        waitingForContract = true;
        console.log('ARMED history');
    } else if (command === 'reconnect' && waitingForContract) {
        waitingForContract = false;
        permitSecondBatch = true;
        console.log('RECONNECTED');
    } else if (command === 'reconnect' && isolated) {
        isolated = false;
        console.log('RECONNECTED');
    } else if ((command === 'accepted' || command === 'missing') && !firstDigest) {
        mode = command;
        console.log('ARMED', mode);
    }
});
server.listen(18443, '127.0.0.1', () => console.log('READY'));
