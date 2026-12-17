package pro.dpsn.warehouse.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import pro.dpsn.warehouse.model.Customer;

public interface CustomerRepository extends JpaRepository<Customer, Long> {
    // Для фильтрации в селекте
    java.util.List<Customer> findByNameContainingIgnoreCase(String name);
}