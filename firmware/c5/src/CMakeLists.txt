idf_component_register(SRCS "main.c" "div.c"
                       INCLUDE_DIRS "../../src"
                       REQUIRES bt esp_driver_uart esp_driver_usb_serial_jtag esp_wifi esp_event esp_timer nvs_flash esp_driver_rmt esp_driver_gpio esp_driver_spi)
