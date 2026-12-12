package az.urlshortener.repository;

import az.urlshortener.entity.UrlEntity;

import org.springframework.data.cassandra.repository.CassandraRepository;

public interface UrlRepository extends CassandraRepository<UrlEntity, String> {
}
