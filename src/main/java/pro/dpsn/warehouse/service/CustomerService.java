package pro.dpsn.warehouse.service;

import pro.dpsn.warehouse.model.Customer;

import java.util.List;

public interface CustomerService {
    List<Customer> getAll();
    Customer create(Customer customer);
    Customer update(Long id, Customer customer);
    void delete(Long id);
    List<Customer> search(String query);
}
