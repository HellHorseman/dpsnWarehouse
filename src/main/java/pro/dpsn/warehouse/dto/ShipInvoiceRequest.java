package pro.dpsn.warehouse.dto;

import lombok.Data;

import java.util.List;

@Data
public class ShipInvoiceRequest {
    private String shippedBy; // ФИО или телефон того, кто нажал кнопку
    private List<Long> unitIds; // ID отсканированных единиц
}