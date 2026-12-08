package pro.dpsn.warehouse.service.impl;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pro.dpsn.warehouse.dto.CreateInvoiceRequest;
import pro.dpsn.warehouse.dto.ImportResult;
import pro.dpsn.warehouse.dto.InvoiceResponse;
import pro.dpsn.warehouse.dto.ReceiveInvoiceRequest;
import pro.dpsn.warehouse.model.*;
import pro.dpsn.warehouse.repo.*;
import pro.dpsn.warehouse.service.InvoiceService;

import java.time.ZonedDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
public class InvoiceServiceImpl implements InvoiceService {

    private final InvoiceRepository invoiceRepository;
    private final UnitRepository unitRepository;
    private final MovementRepository movementRepository;
    private final BulkStockRepository bulkStockRepository;
    private final BoxRepository boxRepository;
    private final BulkItemRepository bulkItemRepository;
    private final UserRepository userRepository;

    @Override
    @Transactional
    public Invoice createInvoice(CreateInvoiceRequest request, String username) {
        Invoice invoice = new Invoice();
        invoice.setCustomer(request.getCustomer());

        // Ищем пользователя по телефону и берем его ФИО
        User creator = userRepository.findByPhone(username).orElse(null);
        String creatorName = (creator != null) ? creator.getFullName() : username;

        invoice.setResponsible(request.getResponsible() != null ? request.getResponsible() : creatorName);
        invoice.setCreatorName(creatorName); // <-- Сохраняем имя в новое поле

        invoice.setStatus("draft");
        invoice.setCreatedAt(ZonedDateTime.now());
        invoice.setUpdatedAt(ZonedDateTime.now());

        for (CreateInvoiceRequest.ItemRequest itemReq : request.getItems()) {
            InvoiceItem item = new InvoiceItem();
            item.setUnitId(itemReq.getUnitId());
            item.setBulkItemId(itemReq.getBulkItemId());
            item.setBoxId(itemReq.getBoxId());
            item.setQtyPlanned(itemReq.getQtyPlanned() != null ? itemReq.getQtyPlanned() : 1);
            item.setQtyShipped(0);
            item.setQtyReturned(0);
            invoice.addItem(item);
        }
        return invoiceRepository.save(invoice);
    }

    @Override
    public InvoiceResponse getInvoiceById(Long id) {
        Invoice invoice = invoiceRepository.findById(id).orElseThrow(() -> new RuntimeException("Накладная не найдена"));
        InvoiceResponse resp = new InvoiceResponse();
        resp.setId(invoice.getId());
        resp.setCustomer(invoice.getCustomer());
        resp.setResponsible(invoice.getResponsible());
        resp.setStatus(invoice.getStatus());
        resp.setCreatedAt(invoice.getCreatedAt());
        resp.setShippedBy(invoice.getShippedBy());
        resp.setCreatorName(invoice.getCreatorName());

        resp.setItems(invoice.getItems().stream().map(item -> {
            InvoiceResponse.ItemDto dto = new InvoiceResponse.ItemDto();
            dto.setId(item.getId());
            dto.setUnitId(item.getUnitId());
            dto.setBulkItemId(item.getBulkItemId());
            dto.setQtyPlanned(item.getQtyPlanned());
            dto.setQtyShipped(item.getQtyShipped());
            dto.setQtyReturned(item.getQtyReturned());
            dto.setBoxId(item.getBoxId());

            if (item.getUnitId() != null) {
                unitRepository.findById(item.getUnitId()).ifPresent(u -> dto.setUnitName(u.getModel().getName() + " (" + u.getSerialNumber() + ")"));
            }
            if (item.getBulkItemId() != null) {
                bulkItemRepository.findById(item.getBulkItemId()).ifPresent(b -> dto.setBulkItemName(b.getName()));
            }
            if (item.getBoxId() != null) {
                boxRepository.findById(item.getBoxId()).ifPresent(b -> dto.setBoxName(b.getName() != null ? b.getName() : b.getCode()));
            }
            return dto;
        }).toList());
        return resp;
    }

    @Override
    public List<InvoiceResponse> getAllInvoices() {
        return invoiceRepository.findAllByOrderByIdDesc().stream().map(i -> getInvoiceById(i.getId())).toList();
    }

    @Override
    @Transactional
    public void shipInvoice(Long invoiceId, List<Long> unitIds, String username) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        // Разрешаем закрывать из черновика или частичной отгрузки
        if (!"draft".equals(invoice.getStatus()) && !"partially_shipped".equals(invoice.getStatus())) {
            throw new RuntimeException("Отгрузить можно только черновик или частично отгруженную накладную");
        }

        User shipper = userRepository.findByPhone(username).orElse(null);
        String shipperName = (shipper != null) ? shipper.getFullName() : username;

        // Просто ставим статус shipped, если всё отсканировано, иначе partially_shipped
        boolean allShipped = invoice.getItems().stream()
                .filter(i -> i.getUnitId() != null)
                .allMatch(i -> i.getQtyShipped() >= i.getQtyPlanned());

        if (allShipped) {
            invoice.setStatus("shipped");
            invoice.setShippedBy(shipperName);
        } else {
            invoice.setStatus("partially_shipped");
            invoice.setShippedBy(shipperName);
        }

        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice);
    }

    @Override
    @Transactional
    public void receiveInvoice(Long invoiceId, ReceiveInvoiceRequest request, String username) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        if (!"shipped".equals(invoice.getStatus()) && !"partially_returned".equals(invoice.getStatus())) {
            throw new RuntimeException("Приёмка возможна только для отгруженных накладных");
        }

        for (InvoiceItem item : invoice.getItems()) {
            // 1. Обработка QR-оборудования
            if (item.getUnitId() != null && request.getUnitIds() != null && request.getUnitIds().contains(item.getUnitId())) {
                if (item.getQtyReturned() > 0) continue; // Уже принято

                Unit unit = unitRepository.findById(item.getUnitId())
                        .orElseThrow(() -> new RuntimeException("Оборудование не найдено"));

                String oldStatus = unit.getStatus();
                unit.setStatus("warehouse");
                unit.setCurrentBoxId(null);
                unit.setUpdatedAt(ZonedDateTime.now());

                // Если не сканировали — ставим флаг
                if (request.getScannedUnitIds() != null && !request.getScannedUnitIds().contains(item.getUnitId())) {
                    unit.setNeedsNewQr(true);
                } else {
                    unit.setNeedsNewQr(false);
                }
                unitRepository.save(unit);

                Movement movement = new Movement();
                movement.setUnitId(unit.getId());
                movement.setInvoiceId(invoice.getId());
                movement.setFromStatus(oldStatus);
                movement.setToStatus("warehouse");
                movement.setComment("Возврат по накладной №" + invoice.getId());
                movementRepository.save(movement);

                item.setQtyReturned(item.getQtyShipped());
            }

            // 2. Обработка мелкого оборудования (bulk)
            if (item.getBulkItemId() != null) {
                // Смотрим, сколько вернули по этому ID
                Integer returnedQty = (request.getBulkReturns() != null)
                        ? request.getBulkReturns().getOrDefault(item.getBulkItemId(), 0)
                        : 0;

                if (returnedQty > 0) {
                    // Проверяем, чтобы не вернули больше, чем отгрузили
                    if (returnedQty > (item.getQtyShipped() - item.getQtyReturned())) {
                        throw new RuntimeException("Нельзя вернуть больше, чем отгружено");
                    }

                    BulkStock stock = bulkStockRepository.findById(item.getBulkItemId())
                            .orElseThrow(() -> new RuntimeException("Мелкое оборудование не найдено"));

                    stock.setQtyOnHand(stock.getQtyOnHand() + returnedQty);
                    bulkStockRepository.save(stock);

                    Movement movement = new Movement();
                    movement.setBulkItemId(item.getBulkItemId());
                    movement.setInvoiceId(invoice.getId());
                    movement.setFromStatus("client");
                    movement.setToStatus("warehouse");
                    movement.setQty(returnedQty);
                    movement.setComment("Возврат по накладной №" + invoice.getId());
                    movementRepository.save(movement);

                    // Увеличиваем счетчик возвращенного
                    item.setQtyReturned(item.getQtyReturned() + returnedQty);
                }
            }
        }

        // Проверяем, всё ли вернули (и QR, и мелкое)
        boolean allReturned = invoice.getItems().stream()
                .allMatch(i -> i.getQtyReturned() >= i.getQtyShipped());

        if (allReturned) {
            invoice.setStatus("returned");
        } else {
            invoice.setStatus("partially_returned");
        }

        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice);
    }

    @Override
    @Transactional
    public void removeItemFromInvoice(Long invoiceId, Long itemId) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        // Разрешаем удалять только из черновика или частично отгруженной
        if (!"draft".equals(invoice.getStatus()) && !"partially_shipped".equals(invoice.getStatus())) {
            throw new RuntimeException("Удалять позиции можно только из черновика или частично отгруженной накладной");
        }

        InvoiceItem item = invoice.getItems().stream()
                .filter(i -> i.getId().equals(itemId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Позиция не найдена"));

        // ЗАПРЕЩАЕМ удалять, если позиция уже отгружена (есть qtyShipped)
        if (item.getQtyShipped() > 0) {
            throw new RuntimeException("Нельзя удалить позицию, которая уже отгружена. Сначала отмените отгрузку сканированием.");
        }

        invoice.getItems().remove(item);
        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice);
    }

    @Override
    @Transactional
    public void addItemToInvoice(Long invoiceId, CreateInvoiceRequest.ItemRequest itemReq) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        if (!"draft".equals(invoice.getStatus())) {
            throw new RuntimeException("Редактировать можно только черновик");
        }

        InvoiceItem item = new InvoiceItem();
        item.setUnitId(itemReq.getUnitId());
        item.setBulkItemId(itemReq.getBulkItemId());
        item.setBoxId(itemReq.getBoxId());
        item.setQtyPlanned(itemReq.getQtyPlanned() != null ? itemReq.getQtyPlanned() : 1);
        item.setQtyShipped(0);
        item.setQtyReturned(0);

        invoice.addItem(item);
        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice);
    }

    @Override
    @Transactional
    public void updateItemQty(Long invoiceId, Long itemId, Integer qty) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        if (!"draft".equals(invoice.getStatus())) {
            throw new RuntimeException("Редактировать можно только черновик");
        }

        InvoiceItem item = invoice.getItems().stream()
                .filter(i -> i.getId().equals(itemId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Позиция не найдена"));

        if (item.getUnitId() != null) {
            throw new RuntimeException("Нельзя изменить количество для серийного оборудования");
        }

        item.setQtyPlanned(qty);
        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice);
    }

    @Override
    public byte[] exportInvoiceToExcel(Long invoiceId) {
        // Заглушка, чтобы компилятор не ругался. Позже реализуем по-настоящему.
        throw new RuntimeException("Экспорт в Excel пока не реализован");
    }

    @Override
    @Transactional
    public ImportResult importInvoiceFromExcel(org.springframework.web.multipart.MultipartFile file, String username) {
        // Заглушка. Если нужно — реализуем по-настоящему.
        throw new RuntimeException("Импорт из Excel пока не реализован");
    }

    @Override
    @Transactional
    public void deleteDraftInvoice(Long invoiceId) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));
        if (!"draft".equals(invoice.getStatus())) {
            throw new RuntimeException("Удалять можно только черновики");
        }
        invoiceRepository.delete(invoice);
    }

    @Override
    @Transactional
    public void updateItemBox(Long invoiceId, Long itemId, Long boxId) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        if (!"draft".equals(invoice.getStatus())) {
            throw new RuntimeException("Менять ящики можно только в черновике");
        }

        InvoiceItem item = invoice.getItems().stream()
                .filter(i -> i.getId().equals(itemId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Позиция не найдена"));

        // Если ящик указан, проверяем, что он существует и свободен
        if (boxId != null) {
            Box box = boxRepository.findById(boxId)
                    .orElseThrow(() -> new RuntimeException("Ящик не найден"));
            if (!"on_stock".equals(box.getStatus())) {
                throw new RuntimeException("Ящик " + box.getCode() + " недоступен (статус: " + box.getStatus() + ")");
            }
        }

        item.setBoxId(boxId);
        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice);
    }

    @Override
    @Transactional
    public InvoiceItem scanAndProcess(Long invoiceId, String qrCode, String username) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        Unit unit = unitRepository.findByQrCode(qrCode)
                .orElseThrow(() -> new RuntimeException("Оборудование с таким QR не найдено"));

        InvoiceItem item = invoice.getItems().stream()
                .filter(i -> unit.getId().equals(i.getUnitId()))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Этого оборудования нет в выбранной накладной"));

        // ЛОГИКА ОТГРУЗКИ И ОТМЕНЫ (для черновика)
        if ("draft".equals(invoice.getStatus()) || "partially_shipped".equals(invoice.getStatus())) {
            if ("warehouse".equals(unit.getStatus())) {
                // Отгружаем
                unit.setStatus("client");
                item.setQtyShipped(item.getQtyPlanned());

                Movement movement = new Movement();
                movement.setUnitId(unit.getId());
                movement.setInvoiceId(invoice.getId());
                movement.setFromStatus("warehouse");
                movement.setToStatus("client");
                movement.setComment("Отгрузка через сканер по накладной №" + invoice.getId());
                movementRepository.save(movement);
            } else if ("client".equals(unit.getStatus())) {
                // ОТМЕНА ОТГРУЗКИ (возврат на склад)
                unit.setStatus("warehouse");
                item.setQtyShipped(0);

                Movement movement = new Movement();
                movement.setUnitId(unit.getId());
                movement.setInvoiceId(invoice.getId());
                movement.setFromStatus("client");
                movement.setToStatus("warehouse");
                movement.setComment("Отмена отгрузки через сканер по накладной №" + invoice.getId());
                movementRepository.save(movement);
            } else {
                throw new RuntimeException("Оборудование в статусе " + unit.getStatus() + " нельзя обработать");
            }
        }
        // ЛОГИКА ПРИЁМКИ (для отгруженной накладной)
        else if ("shipped".equals(invoice.getStatus()) || "partially_returned".equals(invoice.getStatus())) {
            if (item.getQtyReturned() > 0) {
                // ОТМЕНА ПРИЁМКИ
                unit.setStatus("client");
                unit.setCurrentBoxId(null);
                item.setQtyReturned(0);

                Movement movement = new Movement();
                movement.setUnitId(unit.getId());
                movement.setInvoiceId(invoice.getId());
                movement.setFromStatus("warehouse");
                movement.setToStatus("client");
                movement.setComment("Отмена приёмки по накладной №" + invoice.getId());
                movementRepository.save(movement);
            } else {
                // ПРИЁМКА
                unit.setStatus("warehouse");
                unit.setCurrentBoxId(null);
                item.setQtyReturned(item.getQtyShipped());

                Movement movement = new Movement();
                movement.setUnitId(unit.getId());
                movement.setInvoiceId(invoice.getId());
                movement.setFromStatus("client");
                movement.setToStatus("warehouse");
                movement.setComment("Приёмка через сканер по накладной №" + invoice.getId());
                movementRepository.save(movement);
            }
            unit.setUpdatedAt(ZonedDateTime.now());
            unitRepository.save(unit);
        } else {
            throw new RuntimeException("Нельзя сканировать в накладную со статусом " + invoice.getStatus());
        }

        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice); // Сохраняем только обновление времени, статус не трогаем
        return item;
    }

    @Override
    @Transactional
    public void completeReceive(Long invoiceId, String username) {
        Invoice invoice = invoiceRepository.findById(invoiceId)
                .orElseThrow(() -> new RuntimeException("Накладная не найдена"));

        // Разрешаем завершать приёмку для shipped, partially_returned и partially_shipped
        if (!"shipped".equals(invoice.getStatus()) &&
                !"partially_returned".equals(invoice.getStatus()) &&
                !"partially_shipped".equals(invoice.getStatus())) {
            throw new RuntimeException("Завершить приёмку можно только для отгруженной накладной");
        }

        // Проверяем, всё ли вернули (только для QR-оборудования)
        boolean allReturned = invoice.getItems().stream()
                .filter(i -> i.getUnitId() != null)
                .allMatch(i -> i.getQtyReturned() >= i.getQtyShipped());

        if (allReturned) {
            invoice.setStatus("returned");
        } else {
            invoice.setStatus("partially_returned");
        }

        invoice.setUpdatedAt(ZonedDateTime.now());
        invoiceRepository.save(invoice);
    }
}