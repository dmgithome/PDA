// The signed UTF-8 string is the only source of update metadata on the device.
import { createPrivateKey, createPublicKey, sign } from 'node:crypto';
import { readFileSync, writeFileSync, renameSync } from 'node:fs';

const file = process.argv[2];
if (!file || !process.env.UPDATE_SIGNING_KEY || !process.env.UPDATE_PUBLIC_KEY) {
  throw new Error('请提供清单路径、UPDATE_SIGNING_KEY 和 UPDATE_PUBLIC_KEY');
}
const key = createPrivateKey(process.env.UPDATE_SIGNING_KEY);
const spki = createPublicKey(key).export({ type: 'spki', format: 'der' }).toString('base64');
if (key.asymmetricKeyType !== 'rsa' || key.asymmetricKeyDetails.modulusLength < 2048 ||
    spki !== process.env.UPDATE_PUBLIC_KEY.trim()) {
  throw new Error('需要与客户端公钥匹配的 RSA 签名密钥（至少 2048 位）');
}
const manifest = JSON.parse(readFileSync(file, 'utf8'));
if (!['androidpc', 'pda', 'hcw_web_app'].includes(manifest.app) ||
    !/^[A-Za-z0-9][A-Za-z0-9._+-]*\.(apk|zip)$/.test(manifest.file) ||
    !/^[a-f0-9]{64}$/.test(manifest.sha256) || !Number.isSafeInteger(manifest.size) || manifest.size <= 0) {
  throw new Error('更新清单无效');
}
const payload = JSON.stringify(manifest);
const signature = sign('RSA-SHA256', Buffer.from(payload, 'utf8'), key).toString('base64');
writeFileSync(file + '.tmp', JSON.stringify({ payload, signature }, null, 2) + '\n');
renameSync(file + '.tmp', file);
if (process.argv[3]) renameSync(file, process.argv[3]);
