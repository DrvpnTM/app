<?php
/**
 * Dr VPN — diagnostic log receiver (drop-in for a PHP panel, e.g. HestiaCP).
 *
 * Put this file on your site (e.g. https://panel.drvpn.net/report.php) and set its URL as
 * "log_url" in notice.json. The app POSTs a scrubbed JSON report when a connection fails.
 *
 * Reports are appended, one JSON object per line, to logs/YYYY-MM-DD.jsonl in this folder.
 * View them with viewer.php (same folder), protected by the token below.
 *
 * Security:
 *  - Set $TOKEN to a long random string and keep it private (used only by viewer.php).
 *  - The logs/ folder must NOT be web-accessible. This script writes a .htaccess that denies it,
 *    but verify on your server (nginx users: deny /report-logs/ in the vhost).
 */

header('Content-Type: application/json; charset=utf-8');

$TOKEN = 'CHANGE-ME-to-a-long-random-string';   // used by viewer.php
$MAX_BODY = 200 * 1024;                          // 200 KB per report
$DIR = __DIR__ . '/logs';

if ($_SERVER['REQUEST_METHOD'] !== 'POST') {
    http_response_code(405);
    echo json_encode(['ok' => false, 'error' => 'POST only']);
    exit;
}

$raw = file_get_contents('php://input', false, null, 0, $MAX_BODY + 1);
if ($raw === false || strlen($raw) === 0 || strlen($raw) > $MAX_BODY) {
    http_response_code(413);
    echo json_encode(['ok' => false, 'error' => 'bad size']);
    exit;
}

$data = json_decode($raw, true);
if (!is_array($data) || !isset($data['reason'])) {
    http_response_code(400);
    echo json_encode(['ok' => false, 'error' => 'bad json']);
    exit;
}

// Keep only the fields the app sends; cap the log field.
$allowed = ['id','v','code','reason','region','hop','server','brand','model','android','at','log'];
$row = [];
foreach ($allowed as $k) {
    if (isset($data[$k])) {
        $row[$k] = is_string($data[$k]) ? mb_substr($data[$k], 0, 60000) : $data[$k];
    }
}
$row['ip_country'] = $_SERVER['HTTP_CF_IPCOUNTRY'] ?? '';   // Cloudflare country hint, if present
$row['received_at'] = gmdate('c');

if (!is_dir($DIR)) {
    @mkdir($DIR, 0750, true);
    @file_put_contents($DIR . '/.htaccess', "Require all denied\nDeny from all\n");
    @file_put_contents($DIR . '/index.html', '');
}

$file = $DIR . '/' . gmdate('Y-m-d') . '.jsonl';
$line = json_encode($row, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES) . "\n";
if (@file_put_contents($file, $line, FILE_APPEND | LOCK_EX) === false) {
    http_response_code(500);
    echo json_encode(['ok' => false, 'error' => 'write failed']);
    exit;
}

echo json_encode(['ok' => true]);
