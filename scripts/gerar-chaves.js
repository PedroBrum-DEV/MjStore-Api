// Gera as 3 chaves secretas da MjStore. Uso:  node gerar-chaves.js
// Precisa só do Node.js (quem usa o Expo já tem). Nada é enviado para a internet nem salvo em arquivo.
// COPIE as 3 linhas para um cofre de senhas (Bitwarden, 1Password...) e depois cole nas variáveis de ambiente da hospedagem da API.
// NUNCA cole estas chaves em chat, e-mail, código ou repositório (GitHub).
const { randomBytes } = require("crypto");
const jwt = randomBytes(36).toString("base64url");   // 48 caracteres
const enc = randomBytes(32).toString("base64");      // 32 bytes em base64 (cifra o segredo do autenticador dos admins)
const bkp = randomBytes(32).toString("base64");      // 32 bytes em base64 (cifra os backups do banco)
console.log("\nCopie as três linhas abaixo para o seu cofre de senhas:\n");
console.log("JWT_SECRET=" + jwt);
console.log("APP_ENC_KEY=" + enc);
console.log("BACKUP_KEY=" + bkp);
console.log("\nGuarde com cuidado:");
console.log("- Perder a APP_ENC_KEY obriga a refazer o autenticador de todos os administradores.");
console.log("- Perder a BACKUP_KEY deixa os backups ilegíveis.");
console.log("- Trocar a JWT_SECRET derruba todos os logins e invalida os links dos pedidos de quem comprou sem conta.\n");
