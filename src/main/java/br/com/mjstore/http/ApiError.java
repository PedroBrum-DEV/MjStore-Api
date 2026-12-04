package br.com.mjstore.http;

/** Erro com status HTTP. A mensagem vai para o cliente: nunca coloque detalhe interno nela. */
public final class ApiError extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public final int status; public final String codigo;
    public ApiError(int status, String codigo, String msg) { super(msg); this.status = status; this.codigo = codigo; }
    public static ApiError invalido(String msg) { return new ApiError(400, "invalido", msg); }
    public static ApiError naoAutorizado(String msg) { return new ApiError(401, "nao_autorizado", msg); }
    public static ApiError proibido(String msg) { return new ApiError(403, "proibido", msg); }
    public static ApiError naoEncontrado(String msg) { return new ApiError(404, "nao_encontrado", msg); }
    public static ApiError conflito(String msg) { return new ApiError(409, "conflito", msg); }
    public static ApiError limite(String msg) { return new ApiError(429, "limite", msg); }
}
