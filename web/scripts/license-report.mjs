import { readFileSync, readdirSync, existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { join, resolve } from 'node:path';

// Mechanical build artifact generation from the exact installed lockfile tree.
const root = resolve(fileURLToPath(new URL('..', import.meta.url)));
const lock = JSON.parse(readFileSync(join(root, 'package-lock.json'), 'utf8'));
const entries = [];
const texts = ['Shared Wiki workbench — third-party license texts', 'DOMPurify: this project elects the Apache-2.0 option of the offered dual license.', 'Generated from exact installed packages; no application or user data is included.'];
for (const [relative, locked] of Object.entries(lock.packages)) {
  if (!relative.startsWith('node_modules/')) continue;
  const directory = join(root, relative);
  if (!existsSync(join(directory, 'package.json'))) continue;
  const pkg = JSON.parse(readFileSync(join(directory, 'package.json'), 'utf8'));
  const licenses = readdirSync(directory).filter(name => /^(license|licence|copying|notice)([._-]|$)/i.test(name));
  const entry = { name: pkg.name, version: pkg.version, license: pkg.license ?? locked.license ?? 'UNDECLARED', developmentOnly: !!locked.dev, repository: pkg.repository?.url ?? pkg.repository ?? null, licenseFiles: licenses };
  entries.push(entry);
  texts.push(`\n${'='.repeat(72)}\n${pkg.name} ${pkg.version}\nDeclared license: ${entry.license}\n${'='.repeat(72)}`);
  for (const file of licenses) {
    try { texts.push(`\n--- ${file} ---\n${readFileSync(join(directory, file), 'utf8')}`); }
    catch { texts.push(`License entry ${file} is not a regular text file. See upstream package.`); }
  }
  if (!licenses.length) texts.push('No top-level license file shipped in this package; declared license and repository are in dependency-licenses.json.');
}
entries.sort((a, b) => a.name.localeCompare(b.name));
mkdirSync(join(root, 'public', 'third-party'), { recursive: true });
writeFileSync(join(root, 'dependency-licenses.json'), JSON.stringify(entries, null, 2) + '\n');
writeFileSync(join(root, 'public', 'third-party', 'licenses.txt'), texts.join('\n') + '\n');
writeFileSync(join(root, 'public', 'third-party', 'dependency-licenses.json'), JSON.stringify(entries, null, 2) + '\n');
console.log(`Recorded ${entries.length} installed package licenses.`);
