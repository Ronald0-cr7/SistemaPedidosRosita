    package Controlador;

    import Modelo.Pago;
    import Modelo.PagoDAO;
    import servicio.MercadoPagoService;

    import com.google.gson.JsonObject;
    import com.google.gson.JsonParser;

    import jakarta.servlet.annotation.WebServlet;
    import jakarta.servlet.http.HttpServlet;
    import jakarta.servlet.http.HttpServletRequest;
    import jakarta.servlet.http.HttpServletResponse;

    import java.io.IOException;
    import java.time.OffsetDateTime;
    import java.nio.charset.StandardCharsets;
    import java.security.MessageDigest;
    import java.util.HexFormat;
    import java.util.Locale;
    import java.util.UUID;

    import javax.crypto.Mac;
    import javax.crypto.spec.SecretKeySpec;

    @WebServlet(
        name = "SVWebhookPago",
        urlPatterns = {"/SVWebhookPago"}
    )
    public class SVWebhookPago extends HttpServlet {

        @Override
        protected void doPost(
                HttpServletRequest request,
                HttpServletResponse response)
                throws IOException {

            try {

    System.out.println("MP WEBHOOK: Notificación recibida");

                // OBTENER DATOS DE LA NOTIFICACIÓN
                String mpOrderId =
                        request.getParameter("data.id");

                String tipo =
                        request.getParameter("type");

                String firma =
                        request.getHeader("x-signature");

                String requestId =
                        request.getHeader("x-request-id");

                String secreto =
                        System.getenv("MP_WEBHOOK_SECRET");

                // VALIDAR CONFIGURACIÓN
                if (secreto == null || secreto.isBlank()) {

                    System.out.println("MP WEBHOOK: Falta configurar MP_WEBHOOK_SECRET");

                    response.sendError(503);
                    return;
                }

                // VALIDAR DATOS OBLIGATORIOS
                if (mpOrderId == null
                        || firma == null
                        || requestId == null) {

                    System.out.println("MP WEBHOOK: Datos incompletos"
                            + " | ID presente: " + (mpOrderId != null)
                            + " | Firma presente: " + (firma != null)
                            + " | Request ID presente: " + (requestId != null));

                    response.sendError(400);
                    return;
                }

                // VALIDAR FIRMA DEL WEBHOOK
                if (!validarFirma(
                        firma,
                        requestId,
                        mpOrderId,
                        secreto)) {

                    System.out.println("MP WEBHOOK: Firma inválida");

                    response.sendError(401);
                    return;
                }

                System.out.println("MP WEBHOOK: Firma validada correctamente");

                // OBTENER TIPO DE EVENTO DESDE JSON SI ES NECESARIO
                if (tipo == null) {

                    JsonObject cuerpo = JsonParser
                            .parseReader(request.getReader())
                            .getAsJsonObject();

                    tipo = obtenerTexto(cuerpo, "type");
                }

                // PROCESAR SOLAMENTE ÓRDENES
                if (!"order".equals(tipo)) {

                    System.out.println("MP WEBHOOK: Evento no procesado");

                    response.setStatus(200);
                    return;
                }

                MercadoPagoService servicio =
                        new MercadoPagoService();

                PagoDAO pagoDAO = new PagoDAO();

                // CONSULTAR ESTADO REAL EN MERCADO PAGO
                JsonObject orden =
                        servicio.consultarOrden(mpOrderId);

                System.out.println("MP WEBHOOK: Orden consultada correctamente");

                // OBTENER REFERENCIA INTERNA
                String referencia =
                        obtenerTexto(orden, "external_reference");

                if (referencia == null) {

                    System.out.println("MP WEBHOOK: Orden sin referencia interna");

                    response.setStatus(200);
                    return;
                }

                try {

                    UUID.fromString(referencia);

                } catch (IllegalArgumentException e) {

                    System.out.println("MP WEBHOOK: Referencia interna inválida");

                    response.setStatus(200);
                    return;
                }

                // BUSCAR PAGO EN SUPABASE
                Pago pago =
                        pagoDAO.buscarPorId(referencia);

                if (pago == null) {

                    System.out.println("MP WEBHOOK: Pago no encontrado");

                    response.setStatus(200);
                    return;
                }

                if (pago.getMpOrderId() == null) {

                    System.out.println("MP WEBHOOK: Orden todavía no registrada");

                    response.sendError(503);
                    return;
                }

                // VALIDAR IDENTIFICADORES
                if (!mpOrderId.equals(pago.getMpOrderId())
                        || !mpOrderId.equals(
                        obtenerTexto(orden, "id"))) {

                    System.out.println("MP WEBHOOK: Identificadores no coinciden");

                    response.sendError(409);
                    return;
                }

                // VALIDAR MONEDA E IMPORTE
                if (!"PEN".equals(pago.getMoneda())
                        || !"PEN".equals(
                        obtenerTexto(orden, "currency"))
                        || !orden.has("total_amount")
                        || orden.get("total_amount").isJsonNull()
                        || pago.getMonto().compareTo(
                        orden.get("total_amount")
                                .getAsBigDecimal()) != 0) {

                    System.out.println("MP WEBHOOK: Moneda o importe inválido");

                    response.sendError(409);
                    return;
                }

                // OBTENER ESTADOS DE MERCADO PAGO
                String mpStatus =
                        obtenerTexto(orden, "status");

                String mpStatusDetail =
                        obtenerTexto(orden, "status_detail");

                if (mpStatus == null) {

                    System.out.println("MP WEBHOOK: Orden sin estado");

                    response.sendError(503);
                    return;
                }

                System.out.println("MP WEBHOOK: Estado=" + mpStatus
                        + " | Detalle=" + mpStatusDetail);

                String estado;

                // CONVERTIR ESTADO DE MERCADO PAGO
                switch (mpStatus) {

                    case "processed":

                        boolean montoCompleto =
                                orden.has("total_paid_amount")
                                && !orden.get("total_paid_amount").isJsonNull()
                                && pago.getMonto().compareTo(
                                        orden.get("total_paid_amount")
                                                .getAsBigDecimal()) == 0;

                        estado = "accredited".equals(mpStatusDetail)
                                && montoCompleto
                                ? "Aprobado" : "Pendiente";

                        break;

                    case "failed":

                        estado = "Rechazado";
                        break;

                    case "canceled":

                        estado = "Cancelado";
                        break;

                    case "refunded":

                        estado = "Reembolsado";
                        break;

                    case "created":
                    case "processing":
                    case "action_required":

                        estado = "Pendiente";
                        break;

                    default:

                        System.out.println("MP WEBHOOK: Estado no contemplado");

                        response.sendError(503);
                        return;
                }

                // OBTENER FECHA DE ACTUALIZACIÓN
                String fechaActualizacion =
                        obtenerTexto(orden, "last_updated_date");

                if (fechaActualizacion == null) {

                    System.out.println("MP WEBHOOK: Orden sin fecha de actualización");

                    response.sendError(503);
                    return;
                }

                OffsetDateTime actualizadoMP =
                        OffsetDateTime.parse(fechaActualizacion);

                // ACTUALIZAR ESTADO EN SUPABASE
                boolean actualizado =
                        pagoDAO.actualizarEstadoVerificado(
                                pago.getId(),
                                mpOrderId,
                                estado,
                                mpStatus,
                                mpStatusDetail,
                                actualizadoMP
                        );

                System.out.println("MP WEBHOOK: Estado local=" + estado
                        + " | Registro actualizado=" + actualizado);

                // CONFIRMAR RECEPCIÓN
                response.setStatus(200);

            } catch (Exception e) {

    System.err.println("MP WEBHOOK: Error al procesar notificación");

    e.printStackTrace();

    response.sendError(503);
}
        }

        // OBTENER CAMPOS JSON DE FORMA SEGURA
        private String obtenerTexto(
                JsonObject objeto, String campo) {

            if (!objeto.has(campo)
                    || objeto.get(campo).isJsonNull()
                    || !objeto.get(campo).isJsonPrimitive()) {

                return null;
            }

            return objeto.get(campo).getAsString();
        }

        // VALIDAR FIRMA DE MERCADO PAGO
        private boolean validarFirma(
                String firma,
                String requestId,
                String dataId,
                String secreto) throws Exception {

            if (firma == null || requestId == null
                    || dataId == null || secreto == null) {

                return false;
            }

            String ts = null;
            String v1 = null;

            // EXTRAER TIMESTAMP Y FIRMA
            for (String parte : firma.split(",")) {

                String[] valores =
                        parte.trim().split("=", 2);

                if (valores.length == 2) {

                    String clave = valores[0].trim();
                    String valor = valores[1].trim();

                    if ("ts".equals(clave)) {

                        if (ts != null) {
                            return false;
                        }

                        ts = valor;
                    }

                    if ("v1".equals(clave)) {

                        if (v1 != null) {
                            return false;
                        }

                        v1 = valor;
                    }
                }
            }

            // VALIDAR FORMATO
            if (ts == null || v1 == null
                    || !ts.matches("[0-9]+")
                    || !v1.matches("[a-fA-F0-9]{64}")) {

                return false;
            }

            // CONSTRUIR MENSAJE PARA VALIDACIÓN
            String manifest =
                    "id:" + dataId.toLowerCase(Locale.ROOT)
                    + ";request-id:" + requestId
                    + ";ts:" + ts + ";";

            // GENERAR FIRMA HMAC SHA256
            Mac mac = Mac.getInstance("HmacSHA256");

            SecretKeySpec claveSecreta =
                    new SecretKeySpec(
                            secreto.getBytes(StandardCharsets.UTF_8),
                            "HmacSHA256"
                    );

            mac.init(claveSecreta);

            byte[] firmaCalculada =
                    mac.doFinal(
                            manifest.getBytes(StandardCharsets.UTF_8)
                    );

            byte[] firmaRecibida =
                    HexFormat.of().parseHex(v1);

            // COMPARAR FIRMAS DE FORMA SEGURA
            return MessageDigest.isEqual(
                    firmaCalculada,
                    firmaRecibida
            );
        }
    }