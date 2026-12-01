package Controlador;

import Modelo.Pago;
import Modelo.PagoDAO;
import servicio.MercadoPagoService;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.mercadopago.webhook.WebhookSignatureValidator;
import com.mercadopago.exceptions.MPInvalidWebhookSignatureException;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.UUID;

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

            System.out.println(
                    "MP WEBHOOK: Notificación recibida");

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

                System.err.println(
                        "MP WEBHOOK: Falta configurar MP_WEBHOOK_SECRET");

                response.sendError(503);
                return;
            }

            // VALIDAR DATOS OBLIGATORIOS
            if (mpOrderId == null
                    || mpOrderId.isBlank()
                    || firma == null
                    || firma.isBlank()
                    || requestId == null
                    || requestId.isBlank()) {

                System.err.println(
                        "MP WEBHOOK: Datos incompletos");

                response.sendError(400);
                return;
            }

            // VALIDAR FIRMA CON SDK OFICIAL
            if (!validarFirma(
                    firma,
                    requestId,
                    mpOrderId,
                    secreto.trim())) {

                response.sendError(401);
                return;
            }

            System.out.println(
                    "MP WEBHOOK: Firma validada correctamente");

            // OBTENER TIPO DE EVENTO DESDE JSON
            if (tipo == null) {

                JsonObject cuerpo = JsonParser
                        .parseReader(request.getReader())
                        .getAsJsonObject();

                tipo = obtenerTexto(cuerpo, "type");
            }

            // PROCESAR SOLAMENTE ÓRDENES
            if (!"order".equals(tipo)) {

                System.out.println(
                        "MP WEBHOOK: Evento no procesado");

                response.setStatus(200);
                return;
            }

            MercadoPagoService servicio =
                    new MercadoPagoService();

            PagoDAO pagoDAO = new PagoDAO();

            // CONSULTAR ESTADO REAL DE LA ORDEN
            JsonObject orden =
                    servicio.consultarOrden(mpOrderId);

            System.out.println(
                    "MP WEBHOOK: Orden consultada correctamente");

            // OBTENER REFERENCIA INTERNA
            String referencia =
                    obtenerTexto(
                            orden,
                            "external_reference"
                    );

            if (referencia == null) {

                System.err.println(
                        "MP WEBHOOK: Orden sin referencia interna");

                response.setStatus(200);
                return;
            }

            try {

                UUID.fromString(referencia);

            } catch (IllegalArgumentException e) {

                System.err.println(
                        "MP WEBHOOK: Referencia inválida");

                response.setStatus(200);
                return;
            }

            // BUSCAR PAGO EN SUPABASE
            Pago pago =
                    pagoDAO.buscarPorId(referencia);

            if (pago == null) {

                System.err.println(
                        "MP WEBHOOK: Pago no encontrado");

                response.setStatus(200);
                return;
            }

            // VALIDAR REGISTRO DE ORDEN
            if (pago.getMpOrderId() == null) {

                System.err.println(
                        "MP WEBHOOK: Orden todavía no registrada");

                response.sendError(503);
                return;
            }

            // VALIDAR IDENTIFICADORES
            if (!mpOrderId.equals(pago.getMpOrderId())
                    || !mpOrderId.equals(
                            obtenerTexto(orden, "id"))) {

                System.err.println(
                        "MP WEBHOOK: Identificadores no coinciden");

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

                System.err.println(
                        "MP WEBHOOK: Moneda o importe inválido");

                response.sendError(409);
                return;
            }

            // OBTENER ESTADOS DE MERCADO PAGO
            String mpStatus =
                    obtenerTexto(orden, "status");

            String mpStatusDetail =
                    obtenerTexto(orden, "status_detail");

            if (mpStatus == null) {

                System.err.println(
                        "MP WEBHOOK: Orden sin estado");

                response.sendError(503);
                return;
            }

            System.out.println(
                    "MP WEBHOOK: Estado=" + mpStatus
                    + " | Detalle=" + mpStatusDetail);

            String estado;

            // CONVERTIR ESTADO DE MERCADO PAGO
            switch (mpStatus) {

                case "processed":

                    boolean montoCompleto =
                            orden.has("total_paid_amount")

                            && !orden.get(
                                    "total_paid_amount"
                            ).isJsonNull()

                            && pago.getMonto().compareTo(
                                    orden.get(
                                            "total_paid_amount"
                                    ).getAsBigDecimal()) == 0;

                    estado = "accredited".equals(mpStatusDetail)
                            && montoCompleto
                            ? "Aprobado"
                            : "Pendiente";

                    break;

                case "failed":

                    estado = "Rechazado";
                    break;

                case "canceled":

                    estado = "expired".equals(mpStatusDetail)
                            ? "Vencido"
                            : "Cancelado";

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

                    System.err.println(
                            "MP WEBHOOK: Estado no contemplado");

                    response.sendError(503);
                    return;
            }

            // OBTENER FECHA DE ACTUALIZACIÓN
            String fechaActualizacion =
                    obtenerTexto(
                            orden,
                            "last_updated_date"
                    );

            if (fechaActualizacion == null) {

                System.err.println(
                        "MP WEBHOOK: Orden sin fecha de actualización");

                response.sendError(503);
                return;
            }

            OffsetDateTime actualizadoMP =
                    OffsetDateTime.parse(fechaActualizacion);

            // ACTUALIZAR PAGO EN SUPABASE
            boolean actualizado =
                    pagoDAO.actualizarEstadoVerificado(
                            pago.getId(),
                            mpOrderId,
                            estado,
                            mpStatus,
                            mpStatusDetail,
                            actualizadoMP
                    );

            System.out.println(
                    "MP WEBHOOK: Estado local=" + estado
                    + " | Registro actualizado=" + actualizado);

            // CONFIRMAR RECEPCIÓN
            response.setStatus(200);

        } catch (Exception e) {

            System.err.println(
                    "MP WEBHOOK: Error de procesamiento: "
                    + e.getClass().getSimpleName());

            response.sendError(503);
        }
    }

    // OBTENER CAMPOS JSON DE FORMA SEGURA
    private String obtenerTexto(
            JsonObject objeto,
            String campo) {

        if (objeto == null
                || !objeto.has(campo)
                || objeto.get(campo).isJsonNull()
                || !objeto.get(campo).isJsonPrimitive()) {

            return null;
        }

        return objeto.get(campo).getAsString();
    }

    // VALIDAR FIRMA CON SDK OFICIAL
    private boolean validarFirma(
            String firma,
            String requestId,
            String dataId,
            String secreto) {

        try {

            WebhookSignatureValidator.validate(
                    firma,
                    requestId,
                    dataId,
                    secreto
            );

            return true;

        } catch (MPInvalidWebhookSignatureException e) {

            System.err.println(
                    "MP WEBHOOK: Firma rechazada por SDK oficial");

            return false;
        }
    }
}