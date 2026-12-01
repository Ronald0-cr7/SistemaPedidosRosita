package servicio;

import Modelo.Pago;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import Modelo.Pedido;
import Modelo.PedidoDAO;
import Modelo.PedidoDetalle;
import java.util.List;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

public class MercadoPagoService {

    private static final String API_URL =
            "https://api.mercadopago.com/v1/orders";

    private static final String TOKEN =
            System.getenv("MP_ACCESS_TOKEN");

    private final HttpClient clienteHttp =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

    // CREAR ORDEN DE PAGO
    public JsonObject crearOrden(
            Pago pago, String correo) throws Exception {

        validarToken();

        if (pago.getMonto() == null
                || pago.getMonto().signum() <= 0) {

            throw new IllegalArgumentException("Monto inválido");
        }

        if (pago.getId() == null
                || pago.getIdempotencyKey() == null) {

            throw new IllegalArgumentException(
                    "El pago debe tener identificadores");
        }

        if (!"PEN".equals(pago.getMoneda())) {

            throw new IllegalArgumentException("Moneda inválida");
        }

        BigDecimal monto = pago.getMonto()
                .setScale(2, RoundingMode.UNNECESSARY);

        // DATOS DE LA ORDEN
        JsonObject orden = new JsonObject();

        orden.addProperty("type", "online");
        orden.addProperty("processing_mode", "manual");
        orden.addProperty("total_amount", monto.toPlainString());
        orden.addProperty("external_reference", pago.getId());
        orden.addProperty("description", "Pedido Minimarket Rosita");

        // PRODUCTO
       // PRODUCTOS REALES DEL PEDIDO
PedidoDAO pedidoDAO = new PedidoDAO();

Pedido pedido = pedidoDAO.buscar(pago.getPedidoId());

if (pedido == null) {
    throw new IllegalStateException("Pedido no encontrado");
}

List<PedidoDetalle> detalles =
        pedidoDAO.listarDetalles(pago.getPedidoId());

if (detalles == null || detalles.isEmpty()) {
    throw new IllegalStateException("Pedido sin productos");
}

JsonArray items = new JsonArray();
BigDecimal totalItems = BigDecimal.ZERO;

for (PedidoDetalle detalle : detalles) {

    BigDecimal precio = BigDecimal
            .valueOf(detalle.getPrecioUnitario())
            .setScale(2, RoundingMode.UNNECESSARY);

    JsonObject producto = new JsonObject();

    producto.addProperty("title",
            detalle.getNombreProducto());

    producto.addProperty("quantity",
            detalle.getCantidad());

    producto.addProperty("unit_price",
            precio.toPlainString());

    items.add(producto);

    totalItems = totalItems.add(
            precio.multiply(
                    BigDecimal.valueOf(
                            detalle.getCantidad())));
}

// COSTO DE DELIVERY
BigDecimal delivery = BigDecimal
        .valueOf(pedido.getCostoDelibery())
        .setScale(2, RoundingMode.UNNECESSARY);

if (delivery.signum() > 0) {

    JsonObject envio = new JsonObject();

    envio.addProperty("title", "Delivery");
    envio.addProperty("quantity", 1);
    envio.addProperty("unit_price",
            delivery.toPlainString());

    items.add(envio);

    totalItems = totalItems.add(delivery);
}

// VALIDAR IMPORTE TOTAL
if (totalItems.compareTo(monto) != 0) {

    throw new IllegalStateException(
            "El total del pedido no coincide con el pago");
}

orden.add("items", items);

        // DATOS DEL COMPRADOR
        if (correo != null && !correo.isBlank()) {

            JsonObject comprador = new JsonObject();

            comprador.addProperty("email", correo.trim());

            orden.add("payer", comprador);
        }

        // CONFIGURACIÓN DEL CHECKOUT
        JsonObject config = new JsonObject();
config.addProperty(
        "statement_descriptor",
        "MINIMARKETROS"
);
        // Por defecto se ofrecen todos los medios habilitados por Mercado Pago.
        // La exclusión de saldo es opcional y se activa expresamente.
        String excluirSaldo = System.getenv("MP_EXCLUIR_SALDO");
        if (excluirSaldo != null) {
            excluirSaldo = excluirSaldo.trim();
        }

        if ("true".equalsIgnoreCase(excluirSaldo)) {
            JsonObject paymentMethod = new JsonObject();
            JsonArray mediosExcluidos = new JsonArray();
            mediosExcluidos.add("account_money");
            paymentMethod.add("not_allowed_ids", mediosExcluidos);
            config.add("payment_method", paymentMethod);
        } else if (excluirSaldo != null && !excluirSaldo.isBlank()
                && !"false".equalsIgnoreCase(excluirSaldo)) {
            throw new IllegalStateException("MP_EXCLUIR_SALDO debe ser true o false");
        }

        // URL DE RETORNO
        String baseUrl = System.getenv("MP_BASE_URL");

        if (baseUrl != null && !baseUrl.isBlank()) {

            baseUrl = baseUrl.trim().replaceAll("/+$", "");

            String retorno = baseUrl
                    + "/ResultadoPago?pago="
                    + pago.getId();

            JsonObject online = new JsonObject();

            online.addProperty("success_url", retorno);
            online.addProperty("failure_url", retorno);
            online.addProperty("pending_url", retorno);
            online.addProperty("auto_return", "all");

            config.add("online", online);
        }

        if (config.size() > 0) {
            orden.add("config", config);
        }

        // ENVIAR SOLICITUD A MERCADO PAGO
        HttpRequest request = HttpRequest.newBuilder()

                .uri(URI.create(API_URL))
                .timeout(Duration.ofSeconds(20))

                .header("Authorization", "Bearer " + TOKEN.trim())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")

                .header(
                    "X-Idempotency-Key",
                    pago.getIdempotencyKey().toString()
                )

                .POST(HttpRequest.BodyPublishers.ofString(
                        orden.toString()
                ))

                .build();

        HttpResponse<String> respuesta =
                clienteHttp.send(
                        request,
                        HttpResponse.BodyHandlers.ofString()
                );

        if (respuesta.statusCode() != 201) {

            throw errorMercadoPago("crear orden", respuesta);
        }

        return JsonParser.parseString(
                respuesta.body()
        ).getAsJsonObject();
    }

    // CONSULTAR ORDEN DE PAGO
    public JsonObject consultarOrden(
            String mpOrderId) throws Exception {

        validarToken();

        if (mpOrderId == null
                || !mpOrderId.matches("[A-Za-z0-9_-]{1,100}")) {

            throw new IllegalArgumentException(
                    "Identificador de orden inválido");
        }

        HttpRequest request = HttpRequest.newBuilder()

                .uri(URI.create(API_URL + "/" + mpOrderId))
                .timeout(Duration.ofSeconds(15))

                .header("Authorization", "Bearer " + TOKEN.trim())
                .header("Accept", "application/json")

                .GET()
                .build();

        HttpResponse<String> respuesta =
                clienteHttp.send(
                        request,
                        HttpResponse.BodyHandlers.ofString()
                );

        if (respuesta.statusCode() != 200) {

            throw errorMercadoPago("consultar orden", respuesta);
        }

        return JsonParser.parseString(
                respuesta.body()
        ).getAsJsonObject();
    }

    // Registrar solo códigos y nombres conocidos de campos; no el cuerpo,
    // credenciales, correo, URL de checkout ni información del comprador.
    private IllegalStateException errorMercadoPago(
            String operacion, HttpResponse<String> respuesta) {
        Set<String> codigos = new LinkedHashSet<>();
        String cuerpo = respuesta.body() == null ? "" : respuesta.body();

        try {
            JsonElement json = JsonParser.parseString(cuerpo);
            if (json.isJsonObject()) {
                JsonObject error = json.getAsJsonObject();
                agregarCodigo(codigos, error.get("error"));
                agregarCodigo(codigos, error.get("code"));
                for (String campo : new String[]{"errors", "cause"}) {
                    if (error.has(campo) && error.get(campo).isJsonArray()) {
                        for (JsonElement elemento : error.getAsJsonArray(campo)) {
                            if (elemento.isJsonObject()) {
                                agregarCodigo(codigos, elemento.getAsJsonObject().get("code"));
                                agregarCodigo(codigos, elemento.getAsJsonObject().get("error"));
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Una respuesta no JSON también debe conservar el estado HTTP.
        }

        Set<String> campos = new LinkedHashSet<>();
        for (String campo : new String[]{"not_allowed_ids", "not_allowed_types",
                "account_money", "payment_method", "external_reference",
                "total_amount", "payer", "success_url", "idempotency"}) {
            if (cuerpo.contains(campo)) {
                campos.add(campo);
            }
        }

        IllegalStateException error = new IllegalStateException(
                "Mercado Pago: " + operacion + " HTTP " + respuesta.statusCode()
                + "; codigos=" + codigos + "; campos=" + campos);
        System.err.println(error.getMessage());
        return error;
    }

    private void agregarCodigo(Set<String> codigos, JsonElement valor) {
        if (valor == null || !valor.isJsonPrimitive()) {
            return;
        }
        String codigo = valor.getAsString();
        if (codigo.matches("[a-zA-Z0-9_.-]{1,80}")
                && !codigo.startsWith("APP_USR") && !codigo.startsWith("TEST-")) {
            codigos.add(codigo);
        }
    }

    // VALIDAR ACCESS TOKEN
    private void validarToken() {

        if (TOKEN == null || TOKEN.isBlank()) {

            System.err.println("Mercado Pago: falta configurar MP_ACCESS_TOKEN");
            throw new IllegalStateException(
                    "Falta configurar MP_ACCESS_TOKEN");
        }
    }
}
