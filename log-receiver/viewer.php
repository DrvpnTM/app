<?php
/**
 * Dr VPN — diagnostic log viewer. Open https://your-panel/viewer.php?token=YOUR_TOKEN
 * Shows the most recent failure reports, newest first. Set the same $TOKEN as report.php.
 */
$TOKEN = 'CHANGE-ME-to-a-long-random-string';
$DIR = __DIR__ . '/logs';

if (!hash_equals($TOKEN, $_GET['token'] ?? '')) {
    http_response_code(403);
    exit('forbidden');
}

$day = preg_replace('/[^0-9-]/', '', $_GET['day'] ?? gmdate('Y-m-d'));
$file = $DIR . '/' . $day . '.jsonl';
$rows = [];
if (is_file($file)) {
    foreach (array_reverse(file($file, FILE_IGNORE_NEW_LINES)) as $line) {
        $r = json_decode($line, true);
        if (is_array($r)) $rows[] = $r;
    }
}
$days = [];
foreach (glob($DIR . '/*.jsonl') as $f) $days[] = basename($f, '.jsonl');
rsort($days);

header('Content-Type: text/html; charset=utf-8');
?><!doctype html><meta charset="utf-8"><title>Dr VPN reports <?= htmlspecialchars($day) ?></title>
<style>
 body{font:14px system-ui,sans-serif;margin:16px;background:#0f1115;color:#e6e6e6}
 h1{font-size:18px} a{color:#6ab0ff}
 .card{background:#171a21;border:1px solid #262b36;border-radius:10px;padding:10px 12px;margin:10px 0}
 .meta{display:flex;flex-wrap:wrap;gap:8px 16px;margin-bottom:8px}
 .meta b{color:#9fb0c8;font-weight:600}
 .reason{display:inline-block;background:#3a1d1d;color:#ff9a9a;border-radius:6px;padding:1px 8px}
 pre{white-space:pre-wrap;word-break:break-word;background:#0b0d11;border-radius:8px;padding:8px;max-height:320px;overflow:auto;color:#cfd6e0}
 .days{margin:8px 0}
</style>
<h1>Dr VPN — failure reports (<?= count($rows) ?>) · <?= htmlspecialchars($day) ?></h1>
<div class="days">Days:
<?php foreach ($days as $d): ?>
 <a href="?token=<?= urlencode($TOKEN) ?>&day=<?= urlencode($d) ?>"><?= htmlspecialchars($d) ?></a>
<?php endforeach; ?>
</div>
<?php foreach ($rows as $r): ?>
<div class="card">
 <div class="meta">
  <span class="reason"><?= htmlspecialchars($r['reason'] ?? '?') ?></span>
  <span><b>v</b> <?= htmlspecialchars(($r['v'] ?? '?').' ('.($r['code'] ?? '?').')') ?></span>
  <span><b>server</b> <?= htmlspecialchars($r['server'] ?? '?') ?></span>
  <span><b>region</b> <?= htmlspecialchars($r['region'] ?? '?') ?></span>
  <span><b>hop</b> <?= htmlspecialchars($r['hop'] ?? '?') ?></span>
  <span><b>phone</b> <?= htmlspecialchars(($r['brand'] ?? '').' '.($r['model'] ?? '').' / Android '.($r['android'] ?? '')) ?></span>
  <span><b>country</b> <?= htmlspecialchars($r['ip_country'] ?? '') ?></span>
  <span><b>at</b> <?= htmlspecialchars($r['received_at'] ?? '') ?></span>
  <span><b>id</b> <?= htmlspecialchars(mb_substr($r['id'] ?? '', 0, 8)) ?></span>
 </div>
 <pre><?= htmlspecialchars($r['log'] ?? '') ?></pre>
</div>
<?php endforeach; ?>
<?php if (!$rows): ?><p>No reports for this day.</p><?php endif; ?>
