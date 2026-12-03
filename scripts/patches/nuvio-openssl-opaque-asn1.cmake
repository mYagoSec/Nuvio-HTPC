# Apply the OpenSSL 3 opaque-ASN.1 compatibility changes after the pinned
# libtorrent patches have been applied. This avoids depending on line numbers
# that drift as upstream adds patch hunks.
set(nuvio_libtorrent_torrent_cpp "${nuvio_libtorrent_SOURCE_DIR}/src/torrent.cpp")
file(READ "${nuvio_libtorrent_torrent_cpp}" nuvio_torrent_source)
string(REPLACE "\r\n" "\n" nuvio_torrent_source "${nuvio_torrent_source}")

# Keep the declarations available even on OpenSSL builds that only expose the
# ASN.1 types as opaque structs through other headers.
if(NOT nuvio_torrent_source MATCHES "#include <openssl/asn1.h>")
    string(REPLACE
        "#include \"libtorrent/ssl_stream.hpp\""
        "#include <openssl/asn1.h>\n#include \"libtorrent/ssl_stream.hpp\""
        nuvio_torrent_source
        "${nuvio_torrent_source}"
    )
endif()

string(FIND "${nuvio_torrent_source}" "ASN1_IA5STRING* domain = gen->d.dNSName;" nuvio_asn1_domain_pos)
if(nuvio_asn1_domain_pos EQUAL -1)
    if(nuvio_torrent_source MATCHES "ASN1_STRING_get0_data\\(domain\\)")
        message(STATUS "Nuvio OpenSSL ASN.1 compatibility patch already present")
    else()
        message(FATAL_ERROR "Expected libtorrent DNS-certificate source was not found for the OpenSSL 3 compatibility fix")
    endif()
else()
    string(REPLACE
        "ASN1_IA5STRING* domain = gen->d.dNSName;"
        "ASN1_IA5STRING const* domain = gen->d.dNSName;"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "if (domain->type != V_ASN1_IA5STRING || !domain->data || !domain->length) continue;"
        "if (ASN1_STRING_type(domain) != V_ASN1_IA5STRING) continue;"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "auto const* torrent_name = reinterpret_cast<char const*>(domain->data);"
        "auto const* domain_data = ASN1_STRING_get0_data(domain);\n            auto const domain_length = ASN1_STRING_length(domain);\n            if (!domain_data || domain_length <= 0) continue;\n            auto const* torrent_name = reinterpret_cast<char const*>(domain_data);"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "auto const name_length = aux::numeric_cast<std::size_t>(domain->length);"
        "auto const name_length = aux::numeric_cast<std::size_t>(domain_length);"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )

    string(REPLACE
        "X509_NAME* name = X509_get_subject_name(cert);"
        "#if OPENSSL_VERSION_NUMBER >= 0x30000000L && !defined(LIBRESSL_VERSION_NUMBER)\n        const X509_NAME* name = X509_get_subject_name(cert);\n#else\n        X509_NAME* name = X509_get_subject_name(cert);\n#endif"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "ASN1_STRING* common_name = nullptr;"
        "#if OPENSSL_VERSION_NUMBER >= 0x30000000L && !defined(LIBRESSL_VERSION_NUMBER)\n        const ASN1_STRING* common_name = nullptr;\n#else\n        ASN1_STRING* common_name = nullptr;\n#endif"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "X509_NAME_ENTRY* name_entry = X509_NAME_get_entry(name, i);"
        "#if OPENSSL_VERSION_NUMBER >= 0x30000000L && !defined(LIBRESSL_VERSION_NUMBER)\n            const X509_NAME_ENTRY* name_entry = X509_NAME_get_entry(name, i);\n#else\n            X509_NAME_ENTRY* name_entry = X509_NAME_get_entry(name, i);\n#endif"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "if (common_name && common_name->data && common_name->length)"
        "auto const* common_name_data = common_name ? ASN1_STRING_get0_data(common_name) : nullptr;\n        auto const common_name_length = common_name ? ASN1_STRING_length(common_name) : 0;\n        if (common_name_data && common_name_length > 0)"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "auto const* torrent_name = reinterpret_cast<char const*>(common_name->data);"
        "auto const* torrent_name = reinterpret_cast<char const*>(common_name_data);"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
    string(REPLACE
        "auto const name_length = aux::numeric_cast<std::size_t>(common_name->length);"
        "auto const name_length = aux::numeric_cast<std::size_t>(common_name_length);"
        nuvio_torrent_source "${nuvio_torrent_source}"
    )
endif()

file(WRITE "${nuvio_libtorrent_torrent_cpp}" "${nuvio_torrent_source}")
